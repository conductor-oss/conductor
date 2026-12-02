#!/bin/bash
# Proves the existing implementation (base 1f0dfa96d) does not turn thinking off:
# the wire tests from the working tree are run against a clean export of the base.
# Every none_* test must FAIL with an assertion failure; every baseline_* must PASS.
BASE=1f0dfa96d
ROOT="$(pwd)"
TESTDIR=ai/src/test/java/org/conductoross/conductor/ai/thinkingoff
WORK="$ROOT/.cc-cache/thinking-off-base-fails"
fail() { echo "FAIL: $1"; exit 1; }

[ -d "$TESTDIR" ] || fail "$TESTDIR is missing"
ls "$TESTDIR"/*.java >/dev/null 2>&1 || fail "no test classes in $TESTDIR"
git rev-parse --verify -q "$BASE^{commit}" >/dev/null || fail "base commit $BASE not found"

# The build needs a JDK 25 toolchain: keep the caller's JAVA_HOME, fall back to JDK 21 only when unset.
J21=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
if [ -z "${JAVA_HOME:-}" ] && [ -d "$J21" ]; then export JAVA_HOME="$J21"; fi
if [ -d "$ROOT/.cc-cache/gradle" ] && [ -z "$GRADLE_USER_HOME" ]; then
  export GRADLE_USER_HOME="$ROOT/.cc-cache/gradle"
fi

rm -rf "$WORK"
mkdir -p "$WORK/base" || fail "cannot create $WORK/base"
git archive "$BASE" | tar --exclude=.claude -x -C "$WORK/base" || fail "git archive of $BASE failed"
mkdir -p "$WORK/base/$TESTDIR"
cp "$ROOT/$TESTDIR"/*.java "$WORK/base/$TESTDIR/" || fail "cannot copy wire tests into base"

cd "$WORK/base" || fail "cannot enter base export"
bash ./gradlew :conductor-ai:test --tests 'org.conductoross.conductor.ai.thinkingoff.*' \
  --offline --continue --no-daemon --no-configuration-cache > "$WORK/gradle.log" 2>&1
RC=$?

RES="$WORK/base/ai/build/test-results/test"
python3 -I - "$RES" "$WORK/gradle.log" "$RC" <<'PY'
import sys, glob, os
import xml.etree.ElementTree as ET
res, log, rc = sys.argv[1], sys.argv[2], sys.argv[3]
pkg = "org.conductoross.conductor.ai.thinkingoff."
classes = ["AnthropicThinkingOffWireTest", "BedrockThinkingOffWireTest",
           "OpenAIThinkingOffWireTest", "GeminiThinkingOffWireTest", "OllamaThinkingOffWireTest"]
def die(m):
    print("FAIL: " + m); sys.exit(1)
missing = [c for c in classes if not os.path.isfile(f"{res}/TEST-{pkg}{c}.xml")]
if missing:
    die(f"no result XML for {', '.join(missing)} at base (compile or setup failure, gradle rc={rc}, see {log})")
none_n = 0; bad = []
for c in classes:
    root = ET.parse(f"{res}/TEST-{pkg}{c}.xml").getroot()
    for tc in root.iter("testcase"):
        name = tc.get("name", "").replace("()", "")
        failed = tc.find("failure") is not None
        errored = tc.find("error") is not None
        skipped = tc.find("skipped") is not None
        if name.startswith("none_"):
            none_n += 1
            if errored: bad.append(f"{c}.{name} errored instead of failing an assertion")
            elif skipped: bad.append(f"{c}.{name} was skipped")
            elif not failed: bad.append(f"{c}.{name} PASSED at base")
        elif name.startswith("baseline_"):
            if failed or errored or skipped: bad.append(f"{c}.{name} did not pass at base")
if none_n == 0: die("no none_ tests found")
if bad: die("; ".join(bad[:5]))
print(f"OK: {none_n} none_ tests fail by assertion at base, all baseline_ tests pass")
PY
