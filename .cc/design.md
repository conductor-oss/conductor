# Brief: prove reasoningEffort "none" turns thinking off (follow-up to PR 1918)

Design document: `design/reasoning-effort.md` (the per-provider wire mapping and the proof method).
Do NOT change product code in `ai/src/main` unless a wire test proves HEAD wrong; then post `board decide`.

Base commit (the "existing implementation"): `1f0dfa96d`. HEAD has the fix (commits c34d026e6, add86ecb4).

## THE CONTRACT THE CHECKS USE

### Build environment (every Gradle check and item)
- Run from repo root: `./gradlew <tasks> --offline --no-daemon --no-configuration-cache`.
- `GRADLE_USER_HOME` is the harness's `.cc-cache/gradle` when set; scratch files under `.cc-cache/<id>/`.
- If the launcher fails with "Unsupported class file major version", export JAVA_HOME to a JDK the
  wrapper supports (see repo lessons); never edit project Gradle files.

### Wire tests (package `org.conductoross.conductor.ai.thinkingoff`, dir `ai/src/test/java/org/conductoross/conductor/ai/thinkingoff/`)
Rules for every class:
- JUnit 5, one `@Test` method per case below, method names EXACTLY as listed, no other @Test methods.
- Loopback fake: `com.sun.net.httpserver.HttpServer` bound to `127.0.0.1` port 0, canned provider
  reply, records request bodies. No Mockito (inline MockMaker cannot attach in the sandbox), no network.
- Drive the real path: provider `*Configuration` with base URL = loopback ->
  `new AIModelProvider(List.of(config), new org.springframework.core.env.StandardEnvironment())` ->
  `new LLMs(List.of(), <SchemaService or null if unused>, provider, new OkHttpClient()).chatComplete(task, chatCompletion)`
  with a `com.netflix.conductor.model.TaskModel`/`Task` as the signature requires and a
  `ChatCompletion` with `llmProvider`, `model`, one user message, `reasoningEffort`, optionally `thinkingTokenLimit`.
  If `LLMs` cannot be built without Spring, call the provider's own public chat path
  (`AIModel.getChatModel().call(new Prompt("hi", model.getChatOptions(chatCompletion)))`) and say so on the board.
- MUST compile against base `1f0dfa96d`: use only classes/methods that exist there (no
  `OpenAIReasoningEffort`, no `Thinking.disabled()`, no `AnthropicChatModel.thinkingOff`, no
  `BedrockThinkingOffInterceptor`). Assert on parsed JSON of the captured body (Jackson tree).
- Each failing assertion message names the field and the value seen, e.g.
  `thinking.type expected disabled but was <absent>`.

`AnthropicThinkingOffWireTest` (provider `anthropic`, path `/v1/messages`):
- `none_sonnet5_sendsThinkingDisabled` — `claude-sonnet-5`: `thinking.type == "disabled"`, no `thinking.budget_tokens`, no `output_config.effort`
- `none_sonnet55_sendsThinkingBetweenTools` — `claude-sonnet-5-5`: `thinking.type == "between_tools"`, no `output_config.effort`
- `none_haiku55_sendsThinkingDisabled` — `claude-haiku-5-5`: `thinking.type == "disabled"`
- `none_opus55_sendsLowEffortAndNoThinking` — `claude-opus-5-5`: no `thinking`, `output_config.effort == "low"`
- `none_withThinkingTokenLimit_sonnet5_sendsThinkingDisabled` — `claude-sonnet-5`, thinkingTokenLimit 4000: `thinking.type == "disabled"`, no `budget_tokens`
- `baseline_haiku45_none_sendsNoThinking` — `claude-haiku-4-5`: no `thinking` field
- `baseline_sonnet46_thinkingTokenLimit_sendsEnabledBudget` — `claude-sonnet-4-6`, thinkingTokenLimit 4000, no effort: `thinking.type == "enabled"`, `thinking.budget_tokens == 4000`

`BedrockThinkingOffWireTest` (provider `bedrock`, Converse API; endpoint redirected to loopback
with AWS SDK system property `aws.endpointUrlBedrockRuntime` (or `aws.endpointUrl`) set before the
client is built and cleared after; static credentials `test`/`test`, region `us-east-1`; canned Converse reply JSON):
- `none_sonnet55_sendsThinkingBetweenTools` — `us.anthropic.claude-sonnet-5-5-v1:0`: `additionalModelRequestFields.thinking.type == "between_tools"`
- `none_haiku55_sendsThinkingDisabled` — `anthropic.claude-haiku-5-5-v1:0`: `additionalModelRequestFields.thinking.type == "disabled"`
- `baseline_sonnet46_none_sendsNoThinking` — `anthropic.claude-sonnet-4-6-v1:0`: no `additionalModelRequestFields.thinking`

`OpenAIThinkingOffWireTest` (provider `openai`; "effort" = `reasoning.effort` on the Responses API
body or `reasoning_effort` on a chat-completions body, whichever path the provider uses):
- `none_gpt5mini_sendsMinimal` — `gpt-5-mini`: effort `"minimal"`
- `none_o4mini_sendsLow` — `o4-mini`: effort `"low"`
- `none_gpt41mini_sendsNoEffort` — `gpt-4.1-mini`: no effort field
- `none_azure_gpt5mini_sendsMinimal` — provider `azure_openai` (AzureOpenAIConfiguration, deployment/model `gpt-5-mini`): effort `"minimal"`
- `baseline_gpt51_none_sendsNone` — `gpt-5.1`: effort `"none"`
- `baseline_gpt5mini_high_sendsHigh` — `gpt-5-mini`, reasoningEffort `high`: effort `"high"`

`GeminiThinkingOffWireTest` (provider `vertex_ai`/Gemini via `GeminiVertexConfiguration` with baseURL + apiKey):
- `none_gemini25flash_sendsThinkingBudgetZero` — `gemini-2.5-flash`: `generationConfig.thinkingConfig.thinkingBudget == 0`
- `none_gemini25pro_sendsThinkingBudget128` — `gemini-2.5-pro`: `thinkingBudget == 128`
- `none_gemini3flash_sendsThinkingLevelMinimal` — `gemini-3-flash`: `thinkingConfig.thinkingLevel == "minimal"`
- `none_gemini3pro_sendsThinkingLevelLow` — `gemini-3-pro`: `thinkingLevel == "low"`
- `baseline_gemini25flash_thinkingTokenLimit_sendsBudget` — `gemini-2.5-flash`, thinkingTokenLimit 1024, no effort: `thinkingBudget == 1024`

`OllamaThinkingOffWireTest` (provider `ollama`, path `/api/chat`):
- `none_qwen3_sendsThinkFalse` — `qwen3`: body `think == false`
- `baseline_qwen3_high_sendsNoThink` — `qwen3`, reasoningEffort `high`: no `think` key

Total: 23 test cases. Results land in `ai/build/test-results/test/TEST-org.conductoross.conductor.ai.thinkingoff.<Class>.xml`.
Naming rule the proof relies on: `none_*` = fails at base, passes at HEAD; `baseline_*` = passes on both.

### Proof script `ai/scripts/prove-thinking-off.sh`
- Usage: `bash ai/scripts/prove-thinking-off.sh [BASE_REF]`, BASE_REF default `1f0dfa96d`.
- Scratch dir `${PROOF_DIR:-.cc-cache/thinking-off-proof}`; `git archive BASE_REF | tar -x` into `$PROOF_DIR/base`,
  copies `ai/src/test/java/org/conductoross/conductor/ai/thinkingoff/` in, runs
  `./gradlew :conductor-ai:test --tests 'org.conductoross.conductor.ai.thinkingoff.*' --offline --continue --no-configuration-cache` there, then the same on the working tree.
- Prints a markdown table, header exactly `| Test | Base (<sha>) | HEAD |`, one row per test `| <Class>.<method> | FAILED|PASSED | FAILED|PASSED |`,
  then `PROOF: OK` when every `none_*` row is FAILED/PASSED and every `baseline_*` row is PASSED/PASSED, else `PROOF: NOT OK`, exit 0/1.
- `ai/THINKING_OFF_PROOF.md`: what is proved, the command, the base sha `1f0dfa96d`, the table pasted
  verbatim from a real run (the base column FAILED for every `none_*` row) plus, for each provider, one
  quoted base failure message (the wire value the old code sent).

### Live e2e `e2e/src/test/java/io/conductor/e2e/task/LLMThinkingOffTests.java`
- Methods, each `@EnabledIfEnvironmentVariable` on the provider's key:
  `anthropic_reasoningEffortNone_completesWithoutThinking` (ANTHROPIC_API_KEY),
  `openai_reasoningEffortNone_completes` (OPENAI_API_KEY),
  `gemini_reasoningEffortNone_completes` (the key the e2e compose forwards for Gemini; read docker/docker-compose-e2e.yaml).
- Each registers a workflow with one `LLM_CHAT_COMPLETE` task with `"reasoningEffort": "none"`, runs it,
  asserts `COMPLETED` and a non-empty `result`; the Anthropic one also asserts no thinking content in the output.
- Models from env vars with pinned fallbacks (pattern of `ai/.../providers/TestModels.java`).

### Examples
- `ai/examples/39-thinking-off.json`: workflow `name` `thinking_off_workflow`, inputs `llmProvider`, `model`, `question`;
  one `LLM_CHAT_COMPLETE` task with `"reasoningEffort": "none"`.
- `ai/examples/40-thinking-on-vs-off.json`: workflow `name` `thinking_on_vs_off_workflow`; a `FORK_JOIN` with two
  `LLM_CHAT_COMPLETE` tasks on the same model: one `"reasoningEffort": "none"`, one with `thinkingTokenLimit`; then `JOIN`.
- Both listed in `ai/examples/README.md` and in the examples table of `docs/devguide/ai/llm-orchestration.md`.

### Docs
- `docs/devguide/ai/llm-orchestration.md` section heading `### Turning thinking off` keeps a per-provider table with rows
  `Anthropic`, `Google Gemini`, `OpenAI`, `Azure OpenAI`, `AWS Bedrock`, `Ollama`, matching design/reasoning-effort.md, and links to
  `ai/examples/39-thinking-off.json` and `ai/THINKING_OFF_PROOF.md`.
- `ai/README.md` `reasoningEffort` row unchanged in meaning; add a link to `THINKING_OFF_PROOF.md`.
