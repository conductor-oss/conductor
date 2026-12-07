#!/bin/bash
# Before/after proof that reasoningEffort "none" turns thinking off.
#
# Usage: bash ai/scripts/prove-thinking-off.sh [BASE_REF]    (BASE_REF defaults to 1f0dfa96d)
#
# Algorithm:
#   1. Export BASE_REF with `git archive` into $PROOF_DIR/base (the "existing implementation").
#   2. Copy the wire tests (ai/src/test/java/org/conductoross/conductor/ai/thinkingoff/) into that export
#      and run them there. They only use APIs that exist at base, so they compile against the old code.
#   3. Run the same tests on the working tree (HEAD plus uncommitted work).
#   4. Read the JUnit XML of both runs and print one table. A none_* test must FAIL at base and PASS at
#      HEAD; a baseline_* test must PASS on both. Exit 0 and print "PROOF: OK" only when every row holds.
#
# Besides the table, the base failure message of every failing test is written to
# $PROOF_DIR/base-failures.txt (one "<Class>.<method>: <message>" per line).

BASE_REF="${1:-1f0dfa96d}"
ROOT="$(git rev-parse --show-toplevel 2>/dev/null)" || { echo "not inside a git checkout"; exit 1; }
cd "$ROOT" || exit 1
PROOF_DIR="${PROOF_DIR:-.cc-cache/thinking-off-proof}"
mkdir -p "$PROOF_DIR" || { echo "cannot create $PROOF_DIR"; exit 1; }
PROOF_DIR="$(cd "$PROOF_DIR" && pwd)"
TESTDIR=ai/src/test/java/org/conductoross/conductor/ai/thinkingoff
GRADLE_ARGS=(:conductor-ai:test --tests 'org.conductoross.conductor.ai.thinkingoff.*'
             --offline --continue --no-daemon --no-configuration-cache)

[ -d "$TESTDIR" ] || { echo "$TESTDIR is missing"; exit 1; }
BASE_SHA="$(git rev-parse --short=9 --verify -q "$BASE_REF^{commit}")" || { echo "base ref $BASE_REF not found"; exit 1; }

# Keep the caller's JAVA_HOME (the build needs a JDK 25 toolchain); fall back to JDK 21 only when unset.
J21=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
if [ -z "$JAVA_HOME" ] && [ -d "$J21" ]; then export JAVA_HOME="$J21"; fi
if [ -d "$ROOT/.cc-cache/gradle" ] && [ -z "$GRADLE_USER_HOME" ]; then
  export GRADLE_USER_HOME="$ROOT/.cc-cache/gradle"
fi

# --- base run ---
rm -rf "$PROOF_DIR/base"
mkdir -p "$PROOF_DIR/base" || exit 1
git archive "$BASE_REF" | tar -x --exclude=.claude -C "$PROOF_DIR/base" || { echo "git archive of $BASE_REF failed"; exit 1; }
mkdir -p "$PROOF_DIR/base/$TESTDIR"
cp "$ROOT/$TESTDIR"/*.java "$PROOF_DIR/base/$TESTDIR/" || { echo "cannot copy wire tests into base"; exit 1; }
echo "Running wire tests at base $BASE_SHA ..." >&2
( cd "$PROOF_DIR/base" && bash ./gradlew "${GRADLE_ARGS[@]}" > "$PROOF_DIR/base.log" 2>&1 )
echo "base gradle exit code: $? (log: $PROOF_DIR/base.log)" >&2

# --- working tree (HEAD) run ---
rm -rf "$ROOT/ai/build/test-results/test"
echo "Running wire tests on the working tree ..." >&2
bash ./gradlew "${GRADLE_ARGS[@]}" > "$PROOF_DIR/head.log" 2>&1
echo "head gradle exit code: $? (log: $PROOF_DIR/head.log)" >&2

python3 -I - "$PROOF_DIR/base/ai/build/test-results/test" "$ROOT/ai/build/test-results/test" \
    "$BASE_SHA" "$PROOF_DIR/base-failures.txt" <<'PY'
import sys, os, re
import xml.etree.ElementTree as ET

base_dir, head_dir, sha, failures_file = sys.argv[1:5]
pkg = "org.conductoross.conductor.ai.thinkingoff."
classes = ["AnthropicThinkingOffWireTest", "BedrockThinkingOffWireTest", "OpenAIThinkingOffWireTest",
           "GeminiThinkingOffWireTest", "OllamaThinkingOffWireTest"]

def read(d):
    """Return {(class, method): (status, message)} from the JUnit XML in d."""
    out = {}
    for c in classes:
        path = os.path.join(d, "TEST-%s%s.xml" % (pkg, c))
        if not os.path.isfile(path):
            continue
        for tc in ET.parse(path).getroot().iter("testcase"):
            name = tc.get("name", "").replace("()", "")
            bad = tc.find("failure")
            if bad is None:
                bad = tc.find("error")
            if bad is None and tc.find("skipped") is None:
                out[(c, name)] = ("PASSED", "")
            else:
                msg = (bad.get("message") if bad is not None else "skipped") or ""
                out[(c, name)] = ("FAILED", msg.replace("\n", " ").strip())
    return out

base, head = read(base_dir), read(head_dir)
keys = sorted(set(base) | set(head), key=lambda k: (classes.index(k[0]), k[1]))
ok = bool(keys)
rows = ["| Test | Base (%s) | HEAD |" % sha, "|---|---|---|"]
with open(failures_file, "w") as f:
    for k in keys:
        b = base.get(k, ("MISSING", ""))
        h = head.get(k, ("MISSING", ""))
        rows.append("| %s.%s | %s | %s |" % (k[0], k[1], b[0], h[0]))
        if b[0] == "FAILED":
            f.write("%s.%s: %s\n" % (k[0], k[1], b[1]))
        want_base = "FAILED" if k[1].startswith("none_") else "PASSED"
        if not (k[1].startswith("none_") or k[1].startswith("baseline_")):
            ok = False
        elif b[0] != want_base or h[0] != "PASSED":
            ok = False
print("\n".join(rows))
print()
print("PROOF: OK" if ok else "PROOF: NOT OK")
sys.exit(0 if ok else 1)
PY
