# Record and replay LLM responses

The server records every real LLM response as a JSON file while `conductor.ai.record-mode` is on, and plays those files back instead of calling a provider while `conductor.ai.enable-llm-mocks` is on. No SDK-side code changes are needed for either.

## 1. Enable recording on the server

Add these settings to the configuration your server loads. The paths are relative to the server's working directory; use an absolute path if you prefer.

```properties
conductor.integrations.ai.enabled=true
conductor.ai.record-mode=true
conductor.ai.enable-llm-mocks=false
conductor.ai.recordings-directory=./llm-recordings/my-agent-run-1
```

Use a new directory for each recording session. The server creates it.

The real provider still needs its credentials. For OpenAI that is `OPENAI_API_KEY` in the server's environment, which `application.properties` maps to `conductor.ai.openai.api-key`. Restart the server after changing the settings.

## 2. Point the SDK at the server

For the Python SDK:

```bash
export CONDUCTOR_SERVER_URL=http://localhost:8080/api
```

## 3. Run your agent against a real model

Set the agent's model in `provider/model` form, for example:

```python
model="openai/gpt-4o-mini",
```

Run the script normally. Keep its tool workers running and let the agent finish. Every LLM response the server receives is written to the recordings directory.

## 4. Check the recordings

```bash
ls -lh ./llm-recordings/my-agent-run-1/*.json
```

One file per LLM response, numbered in the order they were saved. Keep all of them. Avoid running unrelated agents while recording, because their responses are saved too.

## 5. Replay

Keep the same directory and flip the two mode settings:

```properties
conductor.ai.record-mode=false
conductor.ai.enable-llm-mocks=true
```

Restart the server. Change the agent's model to the mock provider:

```python
model="mock/mockLLM",
```

Use `mock/mockLLM` for every agent you replay, whatever provider recorded it. Run the same agent with the same prompt, instructions, tools, and starting conversation history. Tool workers still run, and their outputs must match the recorded run, including any dates or random values, because the server matches each LLM request against the recorded request content.

A request with no matching recording fails the LLM task with a non-retryable error instead of calling a provider. Two recordings with the same request but different responses stop the server from starting.

Separate per-step output assertions are unnecessary for playback. Request matching already validates the intermediate results that are passed into later LLM calls.

## 6. Re-record an example that SDKs share

The `sdk-agents-playback` CI job replays the agent examples of the Go, Ruby and Rust SDKs against `llm-recordings/`. Each SDK repo replays the same files against the server of its pinned Conductor release tag, so a server and its recordings always come from the same commit.

Re-record an example in the same PR when the change alters what the server sends to the model for that example: a prompt, the history, or the number of model calls. The `sdk-agents-playback` job shows which examples need it: their LLM tasks fail with `No recorded response matches the LLM request`.

Before you re-record, make sure that the change works with real models. Playback replays one recorded run, so it cannot show this.

- Run the live suite, `agentspanRealE2E`, at least 3 times with each model in the table below.
- The suite must have a test for the changed behavior. If it has none, add one first.
- Re-record only when every run passes. A failure that also occurs without the change does not block it. Describe that failure in the PR.

| Provider | Models |
|---|---|
| OpenAI | `gpt-5.6-luna`, `gpt-6-luna`, `gpt-6.2-sol`, `gpt-6.2-astra` |
| Anthropic | `claude-haiku-4-5`, `claude-haiku-5-5`, `claude-sonnet-5-5`, `claude-opus-5-5` |

```bash
export OPENAI_API_KEY=...   # from your secret store; keep it out of command arguments and logs
OPENAI_MODEL=gpt-6-luna ./gradlew :conductor-test-harness:agentspanRealE2E --rerun
```

When `ANTHROPIC_API_KEY` is set, the suite uses Anthropic, and `ANTHROPIC_MODEL` selects the model.

The Go, Ruby and Rust examples send the same requests, so one run with the Go example serves all three.

1. Build the server from the branch:

   ```bash
   ./gradlew :conductor-server:bootJar -x test
   ```

2. Start the HTTP and MCP fixtures, as CI does. Use Python 3.12, the version CI uses. Python 3.13 strips the indentation of docstrings, and the MCP fixture takes its tool descriptions from docstrings. The server puts those descriptions in the system message, so a recording made with Python 3.13 does not match in CI.

   ```bash
   pip install mcp-testkit==1.1.0
   CONDUCTOR_PLAYBACK_WORK_DIR=/tmp/fixtures bash .github/actions/start-playback-services/start-services.sh
   ```

3. For each example, start a fresh record-mode server with a new recordings directory. Use the flags of `.github/actions/start-playback/start-playback.sh`, but replace the mock flag:

   ```bash
   export OPENAI_API_KEY=...   # from your secret store; keep it out of command arguments and logs
   export CONDUCTOR_SECRET_GITHUB_TOKEN=playback-test-key
   export CONDUCTOR_SECRET_HTTP_TEST_API_KEY=playback-test-key
   export CONDUCTOR_SECRET_MCP_TEST_API_KEY=playback-test-key
   java -jar server/build/libs/*-boot.jar --server.port=18091 \
     --spring.datasource.url=jdbc:sqlite:/tmp/rec-02a/record.db \
     --conductor.ai.record-mode=true --conductor.ai.enable-llm-mocks=false \
     --conductor.ai.recordings-directory=/tmp/rec-02a/recordings \
     --conductor.ai.outbound.allowed-origins=http://localhost:3001,http://localhost:3002 \
     --conductor.ai.outbound.allow-private-networks=true
   ```

4. Run the example from `examples/` of the Go SDK's `main` branch. Use the model of the old files (`response.metadata.model`), so that the example keeps its behavior. The `y` answers are the ones the playback test gives to examples that ask a human:

   ```bash
   printf 'y\ny\n' | CONDUCTOR_SERVER_URL=http://localhost:18091/api \
     CONDUCTOR_AGENT_LLM_MODEL=openai/gpt-5.6-luna \
     GITHUB_REPOS_URL='http://localhost:3002/users/Conductor/repos?per_page=5&sort=updated' \
     go run ./agents/cmd 02a_simple_tools
   ```

   For `33_external_workers`, also run `go run ./agents/cmd external-workers` against the same server.

5. Check the outcome on the record-mode server before you stop it. Every run must complete or be rejected by its guardrail. Also keep only a run whose tool results are the same in every SDK: each SDK runs its own copy of the example's tools, and their output can differ. For example, `format_response` in `33_external_workers` prints the keys of its `data` argument. Ruby and Rust print them in the order that the server sends. Go prints the keys of its `recordedOrder` list first, then the other keys sorted. The SDKs agree only when the model uses keys from that list and no nested value. If it did not, record again.

   ```bash
   sh .github/actions/check-playback/check-playback.sh http://localhost:18091/api
   ```

6. Replace the whole `llm-recordings/<example>/` directory with the new files. Do not mix old and new files: the responses of one run depend on each other, and two recordings of the same request with different responses stop the server from starting.

7. Play back all examples as CI does: start a fresh playback server with `.github/actions/start-playback/start-playback.sh`, run `scripts/run-agents-playback.sh <conductor checkout>` from the Go SDK and from the Ruby SDK, then run `check-playback.sh` against that server. A run that only one SDK repeats fails in the CI job of the other SDKs.
