"""Exercise the verdict logic of ai/scripts/prove-thinking-off.sh on synthetic JUnit XML.

The script's table/verdict step is the python heredoc it pipes JUnit XML through. This check
extracts that exact heredoc and runs it on fabricated base/HEAD result dirs, asserting:
  - header '| Test | Base (<sha>) | HEAD |' and one row per test,
  - PROOF: OK / exit 0 when every none_* is FAILED/PASSED and every baseline_* PASSED/PASSED,
  - PROOF: NOT OK / exit 1 when a none_* PASSES at base, a none_* FAILS at HEAD,
    or a baseline_* FAILS at base or HEAD.
No Gradle, no network.
"""
import os
import re
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCRIPT = os.path.join(ROOT, "ai/scripts/prove-thinking-off.sh")
WORK = os.path.join(ROOT, ".cc-cache/verify-proof-verdict")
PKG = "org.conductoross.conductor.ai.thinkingoff."
TESTS = {
    "AnthropicThinkingOffWireTest": ["none_sonnet5_sendsThinkingDisabled", "baseline_haiku45_none_sendsNoThinking"],
    "BedrockThinkingOffWireTest": ["none_haiku55_sendsThinkingDisabled", "baseline_sonnet46_none_sendsNoThinking"],
    "OpenAIThinkingOffWireTest": ["none_gpt5mini_sendsMinimal", "baseline_gpt51_none_sendsNone"],
    "GeminiThinkingOffWireTest": ["none_gemini25flash_sendsThinkingBudgetZero",
                                  "baseline_gemini25flash_thinkingTokenLimit_sendsBudget"],
    "OllamaThinkingOffWireTest": ["none_qwen3_sendsThinkFalse", "baseline_qwen3_high_sendsNoThink"],
}


def die(msg):
    print("FAIL: " + msg)
    sys.exit(1)


src = open(SCRIPT, encoding="utf-8").read()
m = re.search(r"<<'PY'\n(.*?)\nPY\n", src, re.S)
if not m:
    die("cannot find the <<'PY' verdict heredoc in ai/scripts/prove-thinking-off.sh")
verdict = m.group(1)


def write(d, status):
    """status: {(cls, meth): 'PASSED'|'FAILED'}"""
    os.makedirs(d, exist_ok=True)
    for cls, meths in TESTS.items():
        cases = []
        for meth in meths:
            s = status[(cls, meth)]
            body = '<failure message="x expected y but was z" type="AssertionFailedError"/>' if s == "FAILED" else ""
            cases.append('<testcase name="%s()" classname="%s%s" time="0.01">%s</testcase>' % (meth, PKG, cls, body))
        xml = '<?xml version="1.0"?><testsuite name="%s%s" tests="%d">%s</testsuite>' % (PKG, cls, len(cases), "".join(cases))
        open(os.path.join(d, "TEST-%s%s.xml" % (PKG, cls)), "w").write(xml)


def good():
    base, head = {}, {}
    for cls, meths in TESTS.items():
        for meth in meths:
            base[(cls, meth)] = "FAILED" if meth.startswith("none_") else "PASSED"
            head[(cls, meth)] = "PASSED"
    return base, head


def run(name, base, head):
    d = os.path.join(WORK, name)
    shutil.rmtree(d, ignore_errors=True)
    write(os.path.join(d, "base"), base)
    write(os.path.join(d, "head"), head)
    r = subprocess.run([sys.executable, "-I", "-", os.path.join(d, "base"), os.path.join(d, "head"),
                        "abc123def", os.path.join(d, "failures.txt")],
                       input=verdict, capture_output=True, text=True, timeout=60)
    return r.returncode, r.stdout


# 1. correct proof
base, head = good()
rc, out = run("good", base, head)
if "| Test | Base (abc123def) | HEAD |" not in out:
    die("header '| Test | Base (<sha>) | HEAD |' missing from output: %r" % out[:200])
for cls, meths in TESTS.items():
    for meth in meths:
        want = "| %s.%s | %s | PASSED |" % (cls, meth, "FAILED" if meth.startswith("none_") else "PASSED")
        if want not in out:
            die("row %r missing" % want)
if rc != 0 or not re.search(r"^PROOF: OK$", out, re.M):
    die("correct inputs did not give PROOF: OK / exit 0 (rc=%d)" % rc)

# 2..5: each broken proof must be NOT OK / exit 1
broken = []
b, h = good(); b[("AnthropicThinkingOffWireTest", "none_sonnet5_sendsThinkingDisabled")] = "PASSED"
broken.append(("none_passes_at_base", b, h))
b, h = good(); h[("OpenAIThinkingOffWireTest", "none_gpt5mini_sendsMinimal")] = "FAILED"
broken.append(("none_fails_at_head", b, h))
b, h = good(); b[("OllamaThinkingOffWireTest", "baseline_qwen3_high_sendsNoThink")] = "FAILED"
broken.append(("baseline_fails_at_base", b, h))
b, h = good(); h[("GeminiThinkingOffWireTest", "baseline_gemini25flash_thinkingTokenLimit_sendsBudget")] = "FAILED"
broken.append(("baseline_fails_at_head", b, h))
for name, b, h in broken:
    rc, out = run(name, b, h)
    if rc != 1 or not re.search(r"^PROOF: NOT OK$", out, re.M) or re.search(r"^PROOF: OK$", out, re.M):
        die("case %s: expected 'PROOF: NOT OK' and exit 1, got rc=%d, verdict line %r"
            % (name, rc, (re.findall(r"^PROOF:.*$", out, re.M) or ["<none>"])[0]))
print("OK: prove-thinking-off.sh verdict holds for 1 good and %d broken inputs" % len(broken))
