---
description: Architecture reference for the Workflow Message Queue (WMQ) feature in Conductor OSS — push-based message delivery into running workflows via per-workflow queues in the configured store, the PULL_WORKFLOW_MESSAGES system task, and cleanup lifecycle hooks.
---

# Workflow Message Queue (WMQ) — Architecture

## Overview

The Workflow Message Queue (WMQ) is an opt-in Conductor feature that lets external systems push arbitrary JSON messages into a running workflow at any time. The workflow consumes those messages at defined checkpoints using a new system task type: `PULL_WORKFLOW_MESSAGES`.

WMQ introduces a per-workflow message buffer, kept in the server's persistence store (SQLite, Postgres, MySQL or Redis), or in memory when no store provides one. External callers push messages to a REST endpoint. The workflow reads them via the task, which either completes immediately if messages are waiting or stays `IN_PROGRESS` until they arrive.

This is a distinct capability from existing Conductor mechanisms. See [Why not existing mechanisms](#why-not-existing-mechanisms) below.


## Primary use cases

| Use case | Description |
|---|---|
| **Agentic / agent loops** | An AI agent workflow loops and waits for tool results or human confirmations from external callers. The caller pushes a message when the tool responds; the loop unblocks. |
| **Webhook-driven workflows** | An asynchronous HTTP callback needs to feed data into a paused workflow. The callback target is the WMQ push endpoint, not a polling mechanism. |
| **Notification pipelines** | A workflow loops, reads messages in configurable batches, and forks to fan out to multiple channels. |
| **Human-in-the-loop** | Structured human decisions or approval payloads are injected into a running workflow by an operator tool or UI. |


## Why not existing mechanisms

| Mechanism | Why it does not satisfy WMQ requirements |
|---|---|
| **Event handlers** | Operate at the workflow-definition level, not per workflow instance. They cannot target a specific running execution by ID. |
| **WAIT task** | Has no structured message payload. Unblocking via the external completion API carries no data into the task output. |
| **HTTP task** | Requires the workflow to reach out to an endpoint. WMQ inverts that model: the workflow *receives* data pushed by an external party. |


## Architecture components

### 1. Message queue storage

The storage layer is an interface in `core` with one implementation per store.

**Interface:** `com.netflix.conductor.dao.WorkflowMessageQueueDAO`

Operations:
- `push(workflowId, message)` — append a message to the workflow's queue; throws `IllegalStateException` when the queue is full
- `pop(workflowId, maxCount)` — remove and return up to `maxCount` messages from the head
- `claim(workflowId, maxCount, claimant, ordinal)` — return up to `maxCount` messages for a claimant without losing them if the caller fails before recording them. `claimant` names the pull and is the same for every run of it; `ordinal` tells the runs apart (the loop iteration). A repeated call with the same claimant and ordinal returns the same messages. A call with a higher ordinal deletes what the same claimant claimed with a lower one. After that, a call with a lower ordinal gets no new messages. Claims of other claimants stay. Stores without claims fall back to `pop`.
- `size(workflowId)` — return the current queue depth
- `delete(workflowId)` — remove the whole queue

**Implementations**

| Implementation | Wired by | Durable | Claims |
|---|---|---|---|
| `SqliteWorkflowMessageQueueDAO`, `PostgresWorkflowMessageQueueDAO`, `MySQLWorkflowMessageQueueDAO` (table `workflow_message_queue`; shared rules in `JdbcWorkflowMessageQueueDAO`) | `SqliteConfiguration`, `PostgresConfiguration`, `MySQLConfiguration` | yes | yes |
| `RedisWorkflowMessageQueueDAO` (one List per workflow, key `wmq:{workflowId}`) | `RedisWorkflowMessageQueueConfiguration` | yes, with a TTL | no: `RPUSH` to enqueue, `LRANGE` then `LTRIM` to dequeue |
| `InMemoryWorkflowMessageQueueDAO` | `WorkflowMessageQueueConfiguration`, when no other bean exists | no: lost on restart | no |

| Property | Detail |
|---|---|
| Order | FIFO: by an auto-increment sequence (JDBC) or list order (Redis, in memory). |
| TTL | Redis only: configurable, default 24 hours (86,400 seconds), reset on every push. |
| Max size | Configurable cap; default 1,000 messages. A push to a full queue is refused (HTTP 429). With a JDBC store, claimed messages do not count. |

Each stored message is a JSON string conforming to the message schema described below.


### 2. Message schema

Every message is a JSON object with the following fields:

```json
{
  "id": "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
  "workflowId": "8e2c14e1-99ab-4c10-b4a8-a7b0d2f0e123",
  "payload": {
    "decision": "approved",
    "approvedBy": "user@example.com"
  },
  "receivedAt": "2025-06-15T10:30:00Z"
}
```

| Field | Type | Description |
|---|---|---|
| `id` | UUID v4 string | Generated by the push endpoint at ingestion time. Returned to the caller. |
| `workflowId` | string | The workflow instance that owns this message. Redundant with the queue key but included for downstream traceability. |
| `payload` | arbitrary JSON object | The data provided by the external caller. Conductor does not interpret or validate the structure. |
| `receivedAt` | ISO-8601 UTC timestamp | Recorded at ingestion time. |


### 3. REST API

**Endpoint:** `POST /api/workflow/{workflowId}/messages`

**Request body:** arbitrary JSON object (the `payload` field of the message)

**Response:** the generated message `id` as a plain string

**Validation:**
- The target workflow must exist.
- The workflow must be in `RUNNING` status. Pushes to workflows in `PAUSED`, `COMPLETED`, `FAILED`, `TIMED_OUT`, or `TERMINATED` states are rejected with an appropriate HTTP error.
- For a native workflow, its code must not have returned. A message accepted after that would never be handled, so it is rejected with 409.

**Feature flag guard:** The REST controller bean is only registered when the WMQ feature is enabled (see [Feature flag](#6-feature-flag)). When disabled, the endpoint does not exist at all — it is absent from Swagger UI and returns 404.

**Push inside a decide:** The endpoint pushes the message inside `workflowExecutor.decide(workflowId, change)`, which acquires the workflow's execution lock once, loads the workflow, runs the `RUNNING` check and `dao.push()` as the change, and then evaluates the workflow under the same lock. A message is therefore either queued while the workflow is `RUNNING`, or refused because it is not; a push can never pass the check, be acknowledged, and then be discarded by a completion that commits in between. The same evaluation wakes an in-progress `PULL_WORKFLOW_MESSAGES` task without waiting for the next SystemTaskWorker poll interval. See [Interaction with WorkflowSweeper](#interaction-with-workflowsweeper).

**Responses:**

| Status | Condition |
|---|---|
| `200 OK` | The message was queued. Body: the message ID. |
| `404 Not Found` | The workflow does not exist, or the WMQ feature is disabled. |
| `409 Conflict` | The workflow is not `RUNNING`, or it is a native workflow whose code has returned. |
| `429 Too Many Requests` | `dao.push()` refused the message because the queue is at `maxQueueSize`. |
| `503 Service Unavailable` | The workflow is busy: another decide holds its execution lock. Nothing was queued; the caller should retry after the delay in the `Retry-After` header. |


### 4. PULL_WORKFLOW_MESSAGES system task

`PULL_WORKFLOW_MESSAGES` is an async system task (`isAsync() = true`). It integrates with the `SystemTaskWorker` polling loop.

**Task type string:** `PULL_WORKFLOW_MESSAGES`

**Input parameters (from task definition `inputParameters`):**

| Parameter | Type | Default | Description |
|---|---|---|---|
| `batchSize` | int | 1 | Maximum number of messages to dequeue in one invocation. Capped by the server-side `maxBatchSize` configuration. |

**Lifecycle:**

1. **`start()`** — Called once when the task enters `SCHEDULED` state. Sets the task status to `IN_PROGRESS`.
2. **`execute()`** — Called by `SystemTaskWorker` on each poll cycle. Claims up to `batchSize` messages under the task's reference name without the loop iteration, with the iteration as the ordinal (`dao.claim(workflowId, batchSize, name, iteration)`), so running the task again, after its server died mid-run or when two servers run it at once, returns the same messages instead of losing some.
   - If no message is waiting: returns `false`. The task stays `IN_PROGRESS`. `AsyncSystemTaskExecutor` re-queues the task message with a short `callbackAfterSeconds`.
   - If messages are returned: writes the output, sets status to `COMPLETED`, returns `true`.
   - If the store throws: logs a warning and returns `false`; the messages are still queued and the task tries again on the next poll.

**Output fields (on COMPLETED):**

| Field | Type | Description |
|---|---|---|
| `messages` | array of message objects | The dequeued messages, each with `id`, `workflowId`, `payload`, and `receivedAt`. |
| `count` | int | Actual number of messages returned. Always `<= batchSize`. |

**Timeout behavior:** The task respects the `timeoutSeconds` field configured in the workflow task definition or task definition metadata. If the task times out waiting for messages, Conductor applies the standard timeout mechanism and transitions the task to `TIMED_OUT`. No special handling is required in `PULL_WORKFLOW_MESSAGES` itself.


### 5. Configuration properties

The feature is controlled by a `@ConfigurationProperties` class with prefix `conductor.workflow-message-queue`.

| Property | Type | Default | Description |
|---|---|---|---|
| `conductor.workflow-message-queue.enabled` | boolean | `false` | Master switch. All WMQ beans are gated on this being `true`. |
| `conductor.workflow-message-queue.maxQueueSize` | int | 1000 | Maximum number of messages allowed in a single workflow's queue at one time. |
| `conductor.workflow-message-queue.ttlSeconds` | long | 86400 | TTL (seconds) applied to the Redis key. Reset on every push. |
| `conductor.workflow-message-queue.maxBatchSize` | int | 100 | Server-side upper bound on `batchSize` for any single `PULL_WORKFLOW_MESSAGES` execution. |


### 6. Feature flag

```properties
conductor.workflow-message-queue.enabled=false
```

When `false` (the default):
- The REST controller bean is not created.
- The `PULL_WORKFLOW_MESSAGES` system task bean is not created. The task type is unknown to `SystemTaskRegistry`. Any workflow definition referencing it will fail validation.
- No `WorkflowMessageQueueDAO` bean (JDBC, Redis or in-memory) is created.

With the feature disabled, no WMQ bean is created and existing deployments behave as before. The only effect is in SQL deployments: the migrations (SQLite `V9`, Postgres `V20`, MySQL `V12`) create the tables `workflow_message_queue` and `workflow_message_claim`, which stay empty.


### 7. Lifecycle cleanup

When a workflow ends, `WorkflowExecutor` deletes its queue (`dao.delete(workflowId)`) as part of completing or terminating it (terminating also covers `FAILED` and `TIMED_OUT`). Messages still queued at that point were accepted but will never be handled, so Conductor logs a warning with the count and records the `workflow_messages_discarded` counter, tagged with `workflowName`. The counter increases by one for each workflow that ends with queued messages. This is done in the executor, not through a `WorkflowStatusListener`, so it does not conflict with other listener implementations such as the archiving listener.

The Redis TTL configured via `conductor.workflow-message-queue.ttlSeconds` (default 24 hours) is a backstop: any orphaned queue (e.g., after a server crash before a workflow completes) expires automatically. The TTL is reset on every `push`, so active queues are never prematurely expired. The SQL store has no TTL: Conductor deletes a workflow's queue when the workflow ends or is removed.


## Data flows

### Push flow

```
External caller
  └─ POST /api/workflow/{wfId}/messages  (JSON payload)
       └─ WorkflowMessageQueueResource
            ├─ Generate message ID (UUID v4)
            ├─ workflowExecutor.decide(workflowId, change)
            │    ├─ acquire execution lock          ← busy: 503, nothing queued
            │    ├─ load workflow                   ← unknown: 404
            │    ├─ change:
            │    │    ├─ check workflow is RUNNING  ← not RUNNING: 409
            │    │    ├─ native: check code has not returned  ← returned: 409
            │    │    └─ dao.push(workflowId, message)   ← queue full: 429
            │    │         └─ RPUSH wmq:{workflowId} <json>
            │    │         └─ EXPIRE wmq:{workflowId} <ttlSeconds>
            │    ├─ decide (wakes a waiting PULL_WORKFLOW_MESSAGES task)
            │    └─ release execution lock
            └─ Return message ID to caller
```

### Pull flow — message already waiting (happy path)

```
WorkflowExecutor schedules PULL_WORKFLOW_MESSAGES task
  └─ task status: SCHEDULED
       └─ SystemTaskWorker.execute()
            └─ PullWorkflowMessages.start()
                 └─ task status: IN_PROGRESS
                      └─ AsyncSystemTaskExecutor calls PullWorkflowMessages.execute()
                           └─ dao.claim(workflowId, batchSize, ref, iteration) → [message1, ...]
                                └─ task output: { messages: [...], count: N }
                                └─ task status: COMPLETED
                                     └─ WorkflowExecutor.decide() advances workflow
```

### Pull flow — waiting for messages (no messages yet)

```
PullWorkflowMessages.execute()
  └─ dao.claim(workflowId, batchSize, ref, iteration) → []   (queue empty)
       └─ return false
            └─ AsyncSystemTaskExecutor re-queues task with callbackAfterSeconds
                 └─ SystemTaskWorker polls again at next interval
                      └─ [repeat until message arrives]

[Meanwhile, external caller pushes a message via POST /api/workflow/{wfId}/messages]
  └─ the push's own decide (under the execution lock) evaluates the workflow
       └─ AsyncSystemTaskExecutor.execute() triggered
            └─ PullWorkflowMessages.execute()
                 └─ dao.claim(...) → [message]
                      └─ task COMPLETED, workflow advances
```

### Cleanup

When the workflow ends, the executor deletes its queue and logs and counts any messages it discards (see [Lifecycle cleanup](#7-lifecycle-cleanup)). Queue keys left behind otherwise expire via Redis TTL (default 24 hours, reset on every push).


## Interaction with WorkflowSweeper

`PULL_WORKFLOW_MESSAGES` is an async system task (`isAsync() = true`). This means:

1. When the workflow engine schedules the task, it is placed in the system task queue (a `QueueDAO`-backed queue keyed on the task type).
2. `SystemTaskWorkerCoordinator` registers the task with `SystemTaskWorker` at startup, which begins polling its queue.
3. `AsyncSystemTaskExecutor.execute()` is called for each poll. It calls `start()` on first execution and `execute()` on subsequent calls.
4. When `execute()` returns `false` (queue empty), `AsyncSystemTaskExecutor` re-pushes the task ID into the system task queue with a delay of `systemTaskCallbackTime` seconds (configured via `conductor.app.systemTaskWorkerCallbackDuration`).
5. When a message is pushed via the REST API, the push runs inside `workflowExecutor.decide(workflowId, change)`, so the workflow is evaluated immediately. The sweeper re-evaluates the workflow and triggers `AsyncSystemTaskExecutor` for any `IN_PROGRESS` async tasks. This reduces wake-up latency to near-real-time rather than waiting for the full poll interval.

`PULL_WORKFLOW_MESSAGES` overrides `getEvaluationOffset()` to return `Optional.of(1L)`, so the task is re-evaluated every 1 second while waiting for messages instead of the default `systemTaskWorkerCallbackDuration` (30 seconds).


## Failure modes and resilience

| Scenario | Behavior |
|---|---|
| **Store unavailable during push** | `dao.push()` throws an exception. The REST endpoint returns HTTP 500. No message is stored. The caller must retry. |
| **Store unavailable during pull** | `dao.claim()` throws an exception. `PullWorkflowMessages.execute()` logs a warning and leaves the task `IN_PROGRESS`; the messages are still queued, and the next poll tries again. |
| **Workflow terminates while PULL_WORKFLOW_MESSAGES is IN_PROGRESS** | Terminating cancels the pending tasks and deletes the queue key; any messages still queued are discarded, logged, and counted. |
| **Workflow is paused while PULL_WORKFLOW_MESSAGES is IN_PROGRESS** | The task stays `IN_PROGRESS`. Pushes during the pause are refused with HTTP 409, because the workflow is not `RUNNING`; messages queued before the pause stay queued. When the workflow is resumed, `workflowExecutor.decide()` is called, the sweeper re-evaluates, and the task picks up queued messages on the next poll. |
| **Workflow is busy during push** | Another decide holds the workflow's execution lock. The REST endpoint returns HTTP 503 and nothing is queued. The caller must retry. |
| **Queue size exceeded** | `dao.push()` returns an error when the queue has reached `maxQueueSize`. The REST endpoint returns HTTP 429 (Too Many Requests). The caller must handle backpressure. |
| **Very large message payloads** | Payloads are stored inline in the queue entry. For very large data, use an external storage reference pattern: store the data in an object store (S3, GCS, etc.) and put only the reference URL or key in the WMQ payload. This is the same pattern used for Conductor's external payload storage. |
| **Duplicate delivery** | With a JDBC store, a claim is kept under the pull that made it, so a re-run of the same pull gets the same messages and no other pull gets them. The messages stay claimed until the same pull claims in a later loop iteration, or until the workflow ends. Redis and the in-memory store pop instead: a server that dies after popping and before saving the task's output loses those messages. Treat consumed messages as idempotent where possible. |
| **Several Conductor servers** | The queue is shared through the store. With a JDBC store, two servers running the same pull at once get the same claimed messages, and a stale run of an older iteration of a pull claims nothing new (the `ordinal` fence, one for each pull). |


## Security and access control considerations

- The push endpoint receives arbitrary JSON. Conductor does not validate payload structure. Implementors should add authentication/authorization at the API gateway layer.
- The `workflowId` parameter in the push URL is sufficient to target any running workflow. Callers must be trusted or the endpoint must be protected.
- Payload data is stored in the persistence store (with the configured TTL on Redis). Sensitive data in payloads is subject to that store's access controls. Consider encrypting sensitive fields at the application level if required.


## Summary of components

| Component | Location | Purpose |
|---|---|---|
| `WorkflowMessageQueueDAO` | `core` | Interface defining the storage contract |
| `WorkflowMessage` | `common` | POJO representing a single message |
| `WorkflowMessageQueueProperties` | `core` | `@ConfigurationProperties` for all WMQ settings |
| `PullWorkflowMessages` | `core` (system tasks) | System task that dequeues messages into workflow output |
| `JdbcWorkflowMessageQueueDAO` | `core` | Abstract base of the durable SQL stores: the rules that are the same on every database, with claims |
| `SqliteWorkflowMessageQueueDAO` | `sqlite-persistence` | Durable store on SQLite |
| `PostgresWorkflowMessageQueueDAO` | `postgres-persistence` | Durable store on Postgres |
| `MySQLWorkflowMessageQueueDAO` | `mysql-persistence` | Durable store on MySQL |
| `RedisWorkflowMessageQueueDAO` | `redis-persistence` | Redis List implementation of the DAO |
| `InMemoryWorkflowMessageQueueDAO` | `core` | Non-durable fallback |
| `WorkflowMessageQueueConfiguration` | `core` | Spring `@Configuration` that wires up the InMemory DAO (default fallback) |
| `RedisWorkflowMessageQueueConfiguration` | `redis-persistence` | Spring `@Configuration` that wires up the Redis DAO when Redis is active |
| `WorkflowMessageQueueResource` | `rest` | REST controller for the push endpoint |
