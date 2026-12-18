---
description: "Client Metrics — monitor Conductor Java client performance with built-in Prometheus metrics for task polling, execution, updates, payload sizes and HTTP requests."
---
# Client Metrics

When you use the Java client with the Prometheus metrics collector from the `conductor-client-metrics` module, the following metrics are published. Time metrics are in seconds and size metrics are in bytes.

| Name | Purpose | Tags |
| ---- | ------- | ---- |
| task_poll_total | Incremented each time a worker issues a poll request. | taskType |
| task_execution_started_total | Incremented when a polled task is dispatched to the worker function. | taskType |
| task_poll_error_total | Incremented when polling fails with a client-side exception. | taskType, exception |
| task_execute_error_total | Incremented when worker code throws while executing a task. | taskType, exception |
| task_update_error_total | Incremented when reporting a task result back to Conductor fails. | taskType, exception |
| task_ack_failed_total | Incremented when an explicit task ack response is unsuccessful. The task runner uses batch poll responses as ack, so this may not be emitted during normal polling. | taskType |
| task_ack_error_total | Incremented when an explicit task ack call throws. The task runner uses batch poll responses as ack, so this may not be emitted during normal polling. | taskType, exception |
| task_execution_queue_full_total | Incremented when a poll cycle is skipped because all worker threads are busy. | taskType |
| task_paused_total | Incremented when a worker is paused and skips acting on a poll. | taskType |
| thread_uncaught_exceptions_total | Incremented when a worker thread raises an uncaught exception. | exception |
| workflow_start_error_total | Incremented when starting a workflow fails client-side. | workflowType, exception |
| external_payload_used_total | Incremented when external payload storage is used for task or workflow payloads. | entityName, operation, payloadType |
| task_poll_time_seconds | Poll request latency. | taskType, status |
| task_execute_time_seconds | Worker function execution latency. | taskType, status |
| task_update_time_seconds | Latency for reporting a task result back to Conductor. | taskType, status |
| http_api_client_request_seconds | Latency of HTTP requests made by the API client. | method, uri, status |
| task_result_size_bytes | Serialized size of a task result output. | taskType |
| workflow_input_size_bytes | Serialized size of a workflow input. | workflowType, version |
| active_workers | Current number of worker threads actively executing tasks. | taskType |

For `task_poll_time_seconds`, `task_execute_time_seconds` and `task_update_time_seconds`, `status` is `SUCCESS` or `FAILURE`. For `http_api_client_request_seconds`, `status` is the HTTP status code, or `0` when there is no response.

Metrics are created when the first matching event occurs, so a metric appears only after the corresponding worker or client event has happened.

Metrics on the client side supplement the ones collected from the server and help identify network and client-side issues.

For setup and the full metric catalog, see the [`conductor-client-metrics` README](https://github.com/conductor-oss/java-sdk/blob/main/conductor-client-metrics/README.md).
