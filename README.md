<h1 align="center">
  <img src="docs/assets/images/conductor-mark.svg" height="40" align="absmiddle" alt="Conductor">&nbsp;Durable Workflow and Agent Orchestration
</h1>

<p align="center">
  Open-source durable execution for workflows, microservices, and AI agents. Created at Netflix.
</p>

[![GitHub stars](https://img.shields.io/github/stars/conductor-oss/conductor?style=social)](https://github.com/conductor-oss/conductor/stargazers)
[![Github release](https://img.shields.io/github/v/release/conductor-oss/conductor.svg)](https://github.com/conductor-oss/conductor/releases)
[![License](https://img.shields.io/github/license/conductor-oss/conductor.svg)](http://www.apache.org/licenses/LICENSE-2.0)
[![Conductor Slack](https://img.shields.io/badge/Slack-Join%20the%20Community-blueviolet?logo=slack)](https://join.slack.com/t/orkes-conductor/shared_invite/zt-4gilmdmpj-Fu_PxACC60BG4ctur8OeDg)
[![Conductor OSS](https://img.shields.io/badge/Conductor%20OSS-Visit%20Site-blue)](https://conductor-oss.org)

Conductor runs your workflows and agents so they finish. Every completed step is saved, so a crash, a deploy, or a wait of weeks resumes the run instead of starting it over. It began at [Netflix](https://netflixtechblog.com/netflix-conductor-a-microservices-orchestrator-2e8d4771bf40), is free under Apache 2.0, and is maintained by [Orkes](https://orkes.io) and the [community](https://join.slack.com/t/orkes-conductor/shared_invite/zt-4gilmdmpj-Fu_PxACC60BG4ctur8OeDg).

<p align="center">
  <a href="#get-running-in-60-seconds"><b>Get started in 60 seconds</b></a> &nbsp;·&nbsp;
  <a href="https://docs.conductor-oss.org/quickstart/first-agent.html"><b>Build your first agent</b></a> &nbsp;·&nbsp;
  <a href="https://developer.orkescloud.com/"><b>Try it free in the browser</b></a> &nbsp;·&nbsp;
  <a href="https://github.com/conductor-oss/conductor/fork"><b>Fork the repo</b></a>
</p>

<p align="center">
  ⭐ <strong>Star this repo</strong> to follow releases and help other developers find Conductor.
</p>

<p align="center">
  <img src="docs/assets/images/conductor-crash-resume.gif" width="880" alt="A Conductor run survives a server crash: the server is killed while a worker holds a task, restarted, and the run resumes and completes">
</p>

<p align="center">More demos and talks on the <a href="https://www.youtube.com/@orkesio">Orkes YouTube channel</a>.</p>

## Start here

| I want to… | Start with |
|---|---|
| Run Conductor on my laptop | [Two commands](#get-running-in-60-seconds) |
| Build an AI agent | [Your First Agent](https://docs.conductor-oss.org/quickstart/first-agent.html) (Python, Java, TypeScript, C#) |
| Make my LangChain, LangGraph, OpenAI Agents, or ADK agent durable | [Bring your framework agent](https://docs.conductor-oss.org/quickstart/framework-agents.html) |
| Orchestrate microservices and APIs | [Your first workflow](https://docs.conductor-oss.org/quickstart/first-workflow.html) |
| Try it with nothing to install | [Developer Edition](https://developer.orkescloud.com/), free |
| Have my coding assistant build it | [Conductor Skills](#conductor-skills-for-ai-coding-assistants) |
| Contribute | [Good first issues](https://github.com/conductor-oss/conductor/labels/good%20first%20issue) |

---

# Get running in 60 seconds

**Prerequisites:** [Node.js](https://nodejs.org/) v16+ and Java 25+.

```shell
npm install -g @conductor-oss/conductor-cli
conductor server start
```

Open [http://localhost:8080](http://localhost:8080). Your server is running with the built-in UI.

<!-- TODO: verify against live server -->
> **Upgrading from a previous version?** Stop the server, refresh the CLI's cached server JAR, and restart:
> ```shell
> conductor server stop
> conductor server update
> conductor server start
> ```

**Run your first workflow** (it calls an API and parses the response, no workers needed):

```shell
curl -s https://raw.githubusercontent.com/conductor-oss/conductor/main/docs/quickstart/workflow.json -o workflow.json
conductor workflow create workflow.json
conductor workflow start -w hello_workflow --sync
```

> **Note:** `conductor workflow create` returns an error if the workflow already exists. Use `conductor workflow update` to change it.

**Or run it with Docker** (UI included):

```shell
# UI and API at http://localhost:8080
docker run -p 8080:8080 conductoross/conductor:latest
```

Every CLI command has an equivalent REST call. The [Quickstart](https://docs.conductor-oss.org/quickstart/) walks through workers, agents, and replaying runs.

**It's running.** Next, [build an agent](#ai-agent-orchestration-on-both-levels), and ⭐ [star the repo](https://github.com/conductor-oss/conductor) so you see new releases.

---

# Why Conductor

| | |
|---|---|
| **Durable by default** | Every completed step is saved. After a crash, deploy, or restart the run resumes from its last step and runs to completion. [How it works](https://docs.conductor-oss.org/architecture/durable-execution.html) |
| **Designed for failure** | Retries, backoff, timeouts, and compensation are settings on each task, not code you write around every call. |
| **Waits cost nothing** | A human approval, timer, or external signal can wait for days or months. The run sits in storage and holds no threads. |
| **AI agent orchestration** | Write agents in Python, Java, TypeScript, or C#, or bring LangChain, LangGraph, OpenAI Agents, or Google ADK. Native LLM, MCP, and A2A tasks. |
| **Workflow orchestration** | Coordinate microservices, APIs, events, people, and agents in one versioned, inspectable graph. |
| **See every run** | Inspect each step's input, output, timing, and retries in the UI or API. Pause, resume, retry, rerun, restart, or terminate any run. |
| **Safe to change** | Workflows are versioned. Runs in flight finish on the version they started with. |
| **Polyglot workers** | Workers in Java, Python, Go, JavaScript, C#, Ruby, or Rust poll for work, execute, and report. Run them anywhere and scale them independently. |
| **Self-hosted, no lock-in** | Apache 2.0. Redis, Postgres, MySQL, Cassandra, or SQLite for state; Kafka, RabbitMQ, NATS, or Amazon SQS for events. |

---

# AI agent orchestration, on both levels

Inside an agent, a model orchestrates tools. Around the agents, a workflow orchestrates them. Conductor runs both durably.

### 1. An agent orchestrates its tools

A **Conductor Agent** is plain code. Conductor compiles it into a workflow, so every model call and tool call is a saved, retryable step you can inspect.

```shell
pip install 'conductor-python[agents]'
export CONDUCTOR_SERVER_URL=http://localhost:8080/api
```

```python
from conductor.ai.agents import Agent, AgentRuntime, tool

@tool
def get_weather(city: str) -> str:
    return f"Weather for {city}"

agent = Agent(name="weather", model="openai/gpt-4o-mini",
              instructions="Answer concisely.", tools=[get_weather])

with AgentRuntime() as runtime:
    print(runtime.run(agent, "Weather in Seattle?").output)
```

The server calls the model, so export your provider key (for example `OPENAI_API_KEY`) before `conductor server start`. See [Your First Agent](https://docs.conductor-oss.org/quickstart/first-agent.html) for Java, TypeScript, and C#.

**Already have an agent?** Bring one built with [LangChain, LangGraph, OpenAI Agents, Google ADK, or the Vercel AI SDK](https://docs.conductor-oss.org/quickstart/framework-agents.html), and Conductor runs it as a durable execution.

### 2. A workflow orchestrates agents

Deployed agents become `AGENT` tasks. Fan them out, put a human approval between them, or call a remote agent over A2A, next to every other task type.

```json
{
  "name": "research_and_plan",
  "version": 1,
  "tasks": [
    {
      "name": "fork_agents",
      "taskReferenceName": "fork_agents_ref",
      "type": "FORK_JOIN",
      "forkTasks": [
        [{ "name": "run_planner", "taskReferenceName": "run_planner_ref", "type": "AGENT",
           "inputParameters": { "agentType": "conductor", "name": "planner", "prompt": "${workflow.input.prompt}" } }],
        [{ "name": "run_researcher", "taskReferenceName": "run_researcher_ref", "type": "AGENT",
           "inputParameters": { "agentType": "conductor", "name": "researcher", "prompt": "${workflow.input.prompt}" } }]
      ]
    },
    {
      "name": "join_agents",
      "taskReferenceName": "join_agents_ref",
      "type": "JOIN",
      "joinOn": ["run_planner_ref", "run_researcher_ref"]
    }
  ]
}
```

More recipes: [one agent as a step](ai/examples/31-conductor-agent-basic.json), [human in the loop](ai/examples/32-conductor-agent-human-in-loop.json), [parallel agents](ai/examples/33-conductor-agent-multi-agent.json), [cancellation](ai/examples/34-conductor-agent-cancel.json).

### Or build it in the workflow itself

Prefer no agent code? Use the native `LLM_CHAT_COMPLETE`, `LIST_MCP_TOOLS`, `CALL_MCP_TOOL`, and vector tasks directly in a workflow, with Anthropic, OpenAI, Azure OpenAI, Gemini, Bedrock, Mistral, Cohere, Hugging Face, or Ollama. See [LLM orchestration](https://docs.conductor-oss.org/devguide/ai/llm-orchestration.html).

---

# Three ways to run Conductor

| | |
|---|---|
| **Conductor OSS** | Free and open source under Apache 2.0. Self-host it on a laptop or your own infrastructure. Starts with the two commands above. |
| **[Developer Edition](https://developer.orkescloud.com/)** | Free, hosted by Orkes. Run workflows and agents in the browser with nothing to install. |
| **[Orkes Cloud](https://orkes.io/cloud)** | The enterprise service from Orkes: managed clusters hosted by Orkes or in your own AWS, Azure, or Google Cloud account, with SSO, RBAC, audit logs, and support. |

Orkes Conductor has full API and workflow compatibility with Conductor OSS, so a workflow built here runs there unchanged.

---

# Conductor Skills for AI coding assistants

**[Conductor Skills](https://github.com/conductor-oss/conductor-skills)** let AI coding assistants (Claude Code, Gemini CLI, and others) create, run, and manage Conductor workflows and agents from your terminal.

**Claude Code**
```shell
/plugin marketplace add conductor-oss/conductor-skills
/plugin install conductor@conductor-skills
```

**Every detected assistant** (re-run anytime; it only installs for newly detected ones)

```bash
# macOS / Linux
curl -sSL https://conductor-oss.github.io/conductor-skills/install.sh | bash -s -- --all
```

```powershell
# Windows PowerShell
irm https://conductor-oss.github.io/conductor-skills/install.ps1 -OutFile install.ps1; .\install.ps1 -All

# Windows cmd
powershell -c "irm https://conductor-oss.github.io/conductor-skills/install.ps1 -OutFile install.ps1; .\install.ps1 -All"
```

---

# SDKs

| Language | Repository | Install | Agents |
|----------|------------|---------|:------:|
| ☕ Java | [conductor-oss/java-sdk](https://github.com/conductor-oss/java-sdk) | [Maven Central](https://mvnrepository.com/artifact/org.conductoross/conductor-client) | ✓ |
| 🐍 Python | [conductor-oss/python-sdk](https://github.com/conductor-oss/python-sdk) | `pip install conductor-python` | ✓ |
| 🟨 JavaScript / TypeScript | [conductor-oss/javascript-sdk](https://github.com/conductor-oss/javascript-sdk) | `npm install @io-orkes/conductor-javascript` | ✓ |
| 🟣 C# | [conductor-oss/csharp-sdk](https://github.com/conductor-oss/csharp-sdk) | `dotnet add package conductor-csharp` | ✓ |
| 🐹 Go | [conductor-oss/go-sdk](https://github.com/conductor-oss/go-sdk) | `go get github.com/conductor-sdk/conductor-go` | |
| 💎 Ruby | [conductor-oss/ruby-sdk](https://github.com/conductor-oss/ruby-sdk) | `gem install conductor_ruby` | |
| 🦀 Rust | [conductor-oss/rust-sdk](https://github.com/conductor-oss/rust-sdk) | `cargo add conductor-sdk` | |

**Agents** marks the SDKs that author [Conductor Agents](https://docs.conductor-oss.org/devguide/ai/conductor-agents.html). Every SDK writes workers.

---

# Documentation & community

- **[Documentation](https://docs.conductor-oss.org)**: architecture, guides, API reference, and cookbook recipes.
- **[Slack](https://join.slack.com/t/orkes-conductor/shared_invite/zt-4gilmdmpj-Fu_PxACC60BG4ctur8OeDg)**: community discussion and support.
- **[Community Forum](https://community.orkes.io/)**: ask questions and share patterns.
- **[YouTube](https://www.youtube.com/@orkesio)**: demos, tutorials, and talks.

---

<details>
<summary><strong>Backend configuration</strong></summary>

| Backend | Configuration |
|---------|---------------|
| Redis + ES8 (default) | [config-redis-es8.properties](docker/server/config/config-redis-es8.properties) |
| Redis + ES7 (legacy) | [config-redis.properties](docker/server/config/config-redis.properties) |
| Redis + OpenSearch | [config-redis-os.properties](docker/server/config/config-redis-os.properties) |
| Postgres | [config-postgres.properties](docker/server/config/config-postgres.properties) |
| Postgres + ES8 | [config-postgres-es8.properties](docker/server/config/config-postgres-es8.properties) |
| Postgres + ES7 (legacy) | [config-postgres-es7.properties](docker/server/config/config-postgres-es7.properties) |
| MySQL + ES8 | [config-mysql.properties](docker/server/config/config-mysql.properties) |
| Cassandra + ES7 | [config-cassandra-es7.properties](docker/server/config/config-cassandra-es7.properties) |

**Using Valkey?** Conductor's Redis backend uses standard RESP commands only, so [Valkey](https://valkey.io) — the open-source, BSD-3-licensed fork of Redis — works as a drop-in replacement. Point any `config-redis*.properties` file's `conductor.redis.hosts` at your Valkey endpoint; `conductor.db.type` stays `redis_standalone`/`redis_cluster`/`redis_sentinel` since it selects the wire protocol, not the product. See [Redis configuration](docs/documentation/advanced/redis.md#valkey-compatibility) for details.

</details>

---

# Build from source

<details>
<summary><strong>Requirements and instructions</strong></summary>

**Requirements:** Docker Desktop, Java (JDK) 25+, Node.js 18+ and pnpm (for UI)

```shell
git clone https://github.com/conductor-oss/conductor
cd conductor
./gradlew build

# (optional) Build UI (ui-next) and embed it in the server
# ./build_ui_next.sh

# Start local server
cd server
../gradlew bootRun
```

**Run the UI in dev mode (hot-reload at http://localhost:1234):**

Requires a running Conductor server on `http://localhost:8080`. Enable `corepack` once if you haven't already:

```shell
corepack enable
```

Then start the dev server:

```shell
cd ui-next
pnpm install
pnpm dev
```

Open [http://localhost:1234](http://localhost:1234). The UI reloads automatically on file changes.

See the [full build guide](docs/devguide/running/source.md) for details.
</details>

---

# FAQ

<details>
<summary><strong>What is durable execution?</strong></summary>

Durable execution runs code so that every completed step is saved, and a crash resumes the run from the last step instead of starting over. In Conductor, workflow and task state are persisted, a task whose worker dies is retried per its policy, and a run can wait for days without holding a thread. Read [What is durable execution?](https://orkes.io/blog/what-is-durable-execution) and Conductor's [durable execution semantics](https://docs.conductor-oss.org/architecture/durable-execution.html).
</details>

<details>
<summary><strong>What are durable workflows?</strong></summary>

A durable workflow keeps its state through crashes, deploys, and long waits, and resumes without repeating finished work. Every Conductor workflow is durable by default.
</details>

<details>
<summary><strong>What is AI agent orchestration?</strong></summary>

AI agent orchestration (also called agentic orchestration) coordinates AI agents, the tools they call, and the services and people around them. It works on two levels: an agent orchestrates its tools under guardrails and limits, and a workflow orchestrates agents. Conductor runs both as durable workflows. Read [What is AI agent orchestration?](https://orkes.io/blog/what-is-ai-agent-orchestration)
</details>

<details>
<summary><strong>What is workflow orchestration?</strong></summary>

Workflow orchestration coordinates the steps of a process across services, AI agents, and people from one place that decides what runs next, retries failures, and records each result. Read [What is workflow orchestration?](https://orkes.io/blog/what-is-workflow-orchestration)
</details>

<details>
<summary><strong>Is this the same as Netflix Conductor?</strong></summary>

Conductor OSS continues the open-source [Netflix Conductor](https://github.com/Netflix/conductor) project. Netflix created it and runs its own internal version.
</details>

<details>
<summary><strong>Is Conductor open source?</strong></summary>

Yes. Conductor and its SDKs are licensed under Apache 2.0. Self-host it on your own infrastructure with the persistence and messaging backends listed above.
</details>

<details>
<summary><strong>Is this project actively maintained?</strong></summary>

Yes. [Orkes](https://orkes.io) is the primary maintainer, together with the community. Orkes also offers Conductor as the free, hosted [Developer Edition](https://developer.orkescloud.com/) and as [Orkes Cloud](https://orkes.io/cloud), its enterprise service.
</details>

<details>
<summary><strong>Is Orkes Conductor compatible with Conductor OSS?</strong></summary>

Yes. Orkes Conductor is built on Conductor OSS with full API and workflow compatibility.
</details>

<details>
<summary><strong>Can I use my existing agent framework?</strong></summary>

Yes. Keep the agent you built with LangChain, LangGraph, OpenAI Agents, Google ADK, or the Vercel AI SDK, and the Conductor SDK runs it as a durable, inspectable execution. See [Bring Your Framework Agent](https://docs.conductor-oss.org/quickstart/framework-agents.html). Conductor can also call remote agents over A2A.
</details>

<details>
<summary><strong>Can Conductor handle long-running workflows (days, weeks, months)?</strong></summary>

Yes. A run can wait months for a human approval, an external signal, or a timer, then continue where it left off. While it waits it sits in storage and holds no threads. Agents work the same way: if an agent waits three weeks for a review, the next step picks up from the saved state.
</details>

<details>
<summary><strong>What happens to running workflows when I deploy a new version?</strong></summary>

Workflow definitions are versioned. Each run keeps the definition version it started with, so a new version never breaks runs in flight. The server advances each run from its saved state rather than replaying it, and you can change the orchestration without redeploying workers.
</details>

<details>
<summary><strong>Can I replay a workflow after it completes or fails?</strong></summary>

Yes. Restart, rerun, and retry are built in. How long execution history is kept depends on your configuration, and <code>keepLastN</code> intentionally removes older loop iterations.
</details>

<details>
<summary><strong>Why does Conductor separate orchestration from code?</strong></summary>

The orchestration is a versioned, machine-readable graph, and workers are ordinary code in any language. Every path, input, and outcome is inspectable, the graph and the workers change independently, and a service or an LLM can generate a workflow and validate it before it runs.
</details>

<details>
<summary><strong>Can JSON workflows handle branching, loops, and error handling?</strong></summary>

Yes. `SWITCH` branches, `DO_WHILE` loops, `FORK_JOIN` runs work in parallel (including a dynamic fan-out), `SUB_WORKFLOW` composes workflows, and `DYNAMIC` tasks are resolved at runtime. They nest freely. Every task has configurable retries and timeouts, and can be optional or compensated.
</details>

<details>
<summary><strong>Can Conductor scale to my workload?</strong></summary>

Servers and workers scale independently. Task domains, rate limits, concurrency limits, persistence configuration, and metrics let you match throughput and isolation to your environment.
</details>

<details>
<summary><strong>What about developer experience: IDE support, type checking, debugging?</strong></summary>

Workers and agents are plain code in your language, with full IDE support and debugging. The built-in UI designs, runs, and debugs workflows, and shows the input, output, timing, and retry history of every task. Workflow inputs and task I/O can be validated against JSON Schema.
</details>

---

# Get involved

Conductor is built in the open, and every contribution counts.

- **⭐ Star the repo:** it helps other developers find Conductor.
- **🍴 [Fork it](https://github.com/conductor-oss/conductor/fork):** build on it, then send a pull request.
- **💬 [Join Slack](https://join.slack.com/t/orkes-conductor/shared_invite/zt-4gilmdmpj-Fu_PxACC60BG4ctur8OeDg):** show what you built, or ask for help.
- **Report issues:** open an [issue on GitHub](https://github.com/conductor-oss/conductor/issues).
- **Contribute code:** read the [Contribution Guide](CONTRIBUTING.md) and pick a [good first issue](https://github.com/conductor-oss/conductor/labels/good%20first%20issue).
- **Improve docs:** help keep the [documentation](https://github.com/conductor-oss/conductor/tree/main/docs) great.

## Contributors

<a href="https://github.com/conductor-oss/conductor/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=conductor-oss/conductor" />
</a>

---

# Roadmap

[See the Conductor OSS Roadmap](ROADMAP.md). Want to participate? [Reach out](https://forms.gle/P2i1xHrxPQLrjzTB7).

# License

Conductor is licensed under the [Apache 2.0 License](LICENSE).
