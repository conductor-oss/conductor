#!/bin/bash
# Static assertions on the live e2e class, then compile it. Never runs the live tests.
F=e2e/src/test/java/io/conductor/e2e/task/LLMThinkingOffTests.java
fail() { echo "FAIL: $1"; exit 1; }
[ -f "$F" ] || fail "$F does not exist"
for m in anthropic_reasoningEffortNone_completesWithoutThinking openai_reasoningEffortNone_completes gemini_reasoningEffortNone_completes; do
  grep -q "void $m\b" "$F" || fail "method $m not declared"
  # the annotation must sit in the lines just before the method signature
  python3 - "$F" "$m" <<'PY' || fail "method $m lacks @EnabledIfEnvironmentVariable"
import re,sys
src=open(sys.argv[1]).read()
m=re.search(r'((?:\s*@\w+(?:\([^)]*\))?)*)\s*(?:public\s+)?void\s+'+sys.argv[2]+r'\b',src)
sys.exit(0 if m and 'EnabledIfEnvironmentVariable' in m.group(1) else 1)
PY
done
grep -q 'LLM_CHAT_COMPLETE' "$F" || fail "no LLM_CHAT_COMPLETE in $F"
grep -Eq '"reasoningEffort"[^;]*"none"|reasoningEffort[^;]*none' "$F" || fail "reasoningEffort none not set in $F"
OUT=.cc-cache/e2e-thinking-off
mkdir -p "$OUT"
G="./gradlew --offline --no-daemon --no-configuration-cache"
if $G :conductor-e2e:tasks --all 2>/dev/null | grep -q 'spotlessCheck'; then
  TASKS=":conductor-e2e:spotlessCheck :conductor-e2e:compileTestJava"
else
  TASKS=":conductor-e2e:compileTestJava"
fi
$G $TASKS >"$OUT/gradle.log" 2>&1 || { tail -15 "$OUT/gradle.log"; fail "gradle $TASKS failed"; }
echo OK
