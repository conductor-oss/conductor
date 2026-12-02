#!/bin/bash
# Runs the thinkingoff wire tests on the working tree and asserts the exact 23 cases pass.
cd "$(dirname "$0")/../.." || exit 3
ROOT=$(pwd)
LOG="$ROOT/.cc-cache/thinking-off-wire/gradle.log"
mkdir -p "$ROOT/.cc-cache/thinking-off-wire"

if [ -z "${GRADLE_USER_HOME:-}" ] && [ -d "$ROOT/.cc-cache/gradle" ]; then
  export GRADLE_USER_HOME="$ROOT/.cc-cache/gradle"
fi
if [ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi

RES="$ROOT/ai/build/test-results/test"
rm -f "$RES"/TEST-org.conductoross.conductor.ai.thinkingoff.*.xml

./gradlew :conductor-ai:test --tests 'org.conductoross.conductor.ai.thinkingoff.*' \
  --offline --no-daemon --no-configuration-cache >"$LOG" 2>&1
RC=$?

if ! ls "$RES"/TEST-org.conductoross.conductor.ai.thinkingoff.*.xml >/dev/null 2>&1; then
  if grep -qE "Unsupported class file major version|Could not (create|start)|Unable to start the daemon|Could not determine java version" "$LOG"; then
    echo "environment: gradle could not start: $(grep -m1 -E 'Unsupported class|Could not|Unable' "$LOG")"
    exit 3
  fi
  echo "no thinkingoff result XML produced (gradle rc=$RC): $(grep -m1 -E 'error:|FAILED|What went wrong' "$LOG")"
  exit 1
fi

python3 -I - "$RES" <<'PY'
import sys, glob, os
import xml.etree.ElementTree as ET
res = sys.argv[1]
P = "org.conductoross.conductor.ai.thinkingoff."
expected = {
 "AnthropicThinkingOffWireTest": ["none_sonnet5_sendsThinkingDisabled","none_sonnet55_sendsThinkingBetweenTools","none_haiku55_sendsThinkingDisabled","none_opus55_sendsLowEffortAndNoThinking","none_withThinkingTokenLimit_sonnet5_sendsThinkingDisabled","baseline_haiku45_none_sendsNoThinking","baseline_sonnet46_thinkingTokenLimit_sendsEnabledBudget"],
 "BedrockThinkingOffWireTest": ["none_sonnet55_sendsThinkingBetweenTools","none_haiku55_sendsThinkingDisabled","baseline_sonnet46_none_sendsNoThinking"],
 "OpenAIThinkingOffWireTest": ["none_gpt5mini_sendsMinimal","none_o4mini_sendsLow","none_gpt41mini_sendsNoEffort","none_azure_gpt5mini_sendsMinimal","baseline_gpt51_none_sendsNone","baseline_gpt5mini_high_sendsHigh"],
 "GeminiThinkingOffWireTest": ["none_gemini25flash_sendsThinkingBudgetZero","none_gemini25pro_sendsThinkingBudget128","none_gemini3flash_sendsThinkingLevelMinimal","none_gemini3pro_sendsThinkingLevelLow","baseline_gemini25flash_thinkingTokenLimit_sendsBudget"],
 "OllamaThinkingOffWireTest": ["none_qwen3_sendsThinkFalse","baseline_qwen3_high_sendsNoThink"],
}
problems = []
for cls, names in expected.items():
    f = os.path.join(res, "TEST-%s%s.xml" % (P, cls))
    if not os.path.exists(f):
        problems.append("class %s missing" % cls); continue
    seen = {}
    for tc in ET.parse(f).getroot().iter("testcase"):
        n = tc.get("name", "").split("(")[0]
        bad = None
        for tag in ("failure", "error", "skipped"):
            e = tc.find(tag)
            if e is not None:
                bad = "%s: %s" % (tag, (e.get("message") or "")[:150].replace("\n", " "))
        seen[n] = bad
    for n in names:
        if n not in seen:
            problems.append("%s.%s missing" % (cls, n))
        elif seen[n]:
            problems.append("%s.%s %s" % (cls, n, seen[n]))
    for n in seen:
        if n not in names:
            problems.append("%s.%s unexpected extra test" % (cls, n))
if problems:
    print("thinking-off wire: %d problem(s): %s" % (len(problems), " | ".join(problems[:6])))
    sys.exit(1)
print("OK: 23 thinkingoff wire tests passed")
PY
