# Proof: `reasoningEffort: "none"` turns thinking off

This file proves two things about the `LLM_CHAT_COMPLETE` task:

1. The existing implementation (base commit `1f0dfa96d`) cannot turn thinking off. A task with
   `"reasoningEffort": "none"` sends the wrong field, or no thinking field at all, to each provider.
2. The update (commits `c34d026e6` and `add86ecb4`) sends the correct provider-specific field, and every
   other `reasoningEffort` value and `thinkingTokenLimit` still sends exactly what it sent at base.

## How it is proved

The wire tests in `ai/src/test/java/org/conductoross/conductor/ai/thinkingoff/` build the real provider
configuration, point its base URL at a loopback `HttpServer`, call `LLMs.chatComplete(...)` (the same entry
point the worker uses) and assert on the JSON body the provider put on the wire. They only use classes that
exist at base, so the identical files compile and run against the old code.

- `none_*` tests: `reasoningEffort: "none"`. They must FAIL at base and PASS at HEAD.
- `baseline_*` tests: behaviour that must not change (older models, `thinkingTokenLimit`, other effort values).
  They must PASS at base and at HEAD.

## Reproduce

```
bash ai/scripts/prove-thinking-off.sh [BASE_REF]    # BASE_REF defaults to 1f0dfa96d
```

The script exports the base with `git archive` into `.cc-cache/thinking-off-proof/base`, copies the wire tests
in, runs `./gradlew :conductor-ai:test --tests 'org.conductoross.conductor.ai.thinkingoff.*' --offline --continue`
there and then on the working tree, and prints the table below. It exits 0 and prints `PROOF: OK` only when every
`none_*` row is FAILED/PASSED and every `baseline_*` row is PASSED/PASSED. Base failure messages are written to
`.cc-cache/thinking-off-proof/base-failures.txt`.

## Result (base `1f0dfa96d`)

| Test | Base (1f0dfa96d) | HEAD |
|---|---|---|
| AnthropicThinkingOffWireTest.baseline_haiku45_none_sendsNoThinking | PASSED | PASSED |
| AnthropicThinkingOffWireTest.baseline_sonnet46_thinkingTokenLimit_sendsEnabledBudget | PASSED | PASSED |
| AnthropicThinkingOffWireTest.none_haiku55_sendsThinkingDisabled | FAILED | PASSED |
| AnthropicThinkingOffWireTest.none_opus55_sendsLowEffortAndNoThinking | FAILED | PASSED |
| AnthropicThinkingOffWireTest.none_sonnet55_sendsThinkingBetweenTools | FAILED | PASSED |
| AnthropicThinkingOffWireTest.none_sonnet5_sendsThinkingDisabled | FAILED | PASSED |
| AnthropicThinkingOffWireTest.none_withThinkingTokenLimit_sonnet5_sendsThinkingDisabled | FAILED | PASSED |
| BedrockThinkingOffWireTest.baseline_sonnet46_none_sendsNoThinking | PASSED | PASSED |
| BedrockThinkingOffWireTest.none_haiku55_sendsThinkingDisabled | FAILED | PASSED |
| BedrockThinkingOffWireTest.none_sonnet55_sendsThinkingBetweenTools | FAILED | PASSED |
| OpenAIThinkingOffWireTest.baseline_gpt51_none_sendsNone | PASSED | PASSED |
| OpenAIThinkingOffWireTest.baseline_gpt5mini_high_sendsHigh | PASSED | PASSED |
| OpenAIThinkingOffWireTest.none_azure_gpt5mini_sendsMinimal | FAILED | PASSED |
| OpenAIThinkingOffWireTest.none_gpt41mini_sendsNoEffort | FAILED | PASSED |
| OpenAIThinkingOffWireTest.none_gpt5mini_sendsMinimal | FAILED | PASSED |
| OpenAIThinkingOffWireTest.none_o4mini_sendsLow | FAILED | PASSED |
| GeminiThinkingOffWireTest.baseline_gemini25flash_thinkingTokenLimit_sendsBudget | PASSED | PASSED |
| GeminiThinkingOffWireTest.none_gemini25flash_sendsThinkingBudgetZero | FAILED | PASSED |
| GeminiThinkingOffWireTest.none_gemini25pro_sendsThinkingBudget128 | FAILED | PASSED |
| GeminiThinkingOffWireTest.none_gemini3flash_sendsThinkingLevelMinimal | FAILED | PASSED |
| GeminiThinkingOffWireTest.none_gemini3pro_sendsThinkingLevelLow | FAILED | PASSED |
| OllamaThinkingOffWireTest.baseline_qwen3_high_sendsNoThink | PASSED | PASSED |
| OllamaThinkingOffWireTest.none_qwen3_sendsThinkFalse | FAILED | PASSED |

PROOF: OK

## What the old code sent (one base failure message per provider)

| Provider | Test | Base failure message |
|---|---|---|
| Anthropic | `none_sonnet5_sendsThinkingDisabled` | `thinking.type expected disabled but was <absent>` (the model keeps thinking) |
| Anthropic | `none_opus55_sendsLowEffortAndNoThinking` | `output_config.effort expected low but was "none"` (the raw value is forwarded) |
| Bedrock | `none_sonnet55_sendsThinkingBetweenTools` | `additionalModelRequestFields.thinking.type expected between_tools but was <absent>` |
| OpenAI | `none_gpt5mini_sendsMinimal` | `reasoning.effort expected minimal but was "none"` (gpt-5-mini rejects `none`) |
| Azure OpenAI | `none_azure_gpt5mini_sendsMinimal` | `reasoning.effort expected minimal but was "none"` |
| Gemini | `none_gemini25flash_sendsThinkingBudgetZero` | `generationConfig.thinkingConfig.thinkingBudget expected 0 but was <absent>` |
| Ollama | `none_qwen3_sendsThinkFalse` | `think expected false but was <absent>` |

Other base failures worth noting: with `thinkingTokenLimit` set on `claude-sonnet-5`, `"none"` still sent
`thinking.type "enabled"`; and `gpt-4.1-mini` received `reasoning.effort "none"`, which non-reasoning models reject.

## Live end to end

`e2e/src/test/java/io/conductor/e2e/task/LLMThinkingOffTests.java` runs a workflow with
`"reasoningEffort": "none"` against real providers (gated on each provider's API key). Each task also
sends `"reasoningSummary": "auto"`, so any thinking the model did would appear in the task output's
`reasoning` field; the tests require `reasoning` to be blank, and `reasoningTokens` to be null or 0 on
models that can turn thinking off completely (Anthropic, `gpt-5.1` and later, `gemini-2.5-flash`). Examples:
`ai/examples/39-thinking-off.json` and `ai/examples/40-thinking-on-vs-off.json`.
