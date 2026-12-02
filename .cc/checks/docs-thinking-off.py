import re, subprocess, sys

def fail(msg):
    print("FAIL: " + msg)
    sys.exit(1)

def read(p):
    try:
        with open(p, encoding="utf-8") as f:
            return f.read()
    except OSError as e:
        fail("cannot read %s: %s" % (p, e))

# ---- devguide section ----
doc = read("docs/devguide/ai/llm-orchestration.md").split("\n")
start = None
in_fence = False
for i, l in enumerate(doc):
    if l.lstrip().startswith("```"):
        in_fence = not in_fence
    if not in_fence and l.strip() == "### Turning thinking off":
        start = i
        break
if start is None:
    fail("heading '### Turning thinking off' missing in llm-orchestration.md")
sec = []
in_fence = False
for l in doc[start + 1:]:
    if l.lstrip().startswith("```"):
        in_fence = not in_fence
    elif not in_fence and re.match(r"^#{1,3}\s", l):
        break
    sec.append(l)
text = "\n".join(sec)
for prov in ["Anthropic", "Google Gemini", "OpenAI", "Azure OpenAI", "AWS Bedrock", "Ollama"]:
    if not re.search(r"^\|\s*\**%s\**\s*\|" % re.escape(prov), text, re.M):
        fail("table row for provider '%s' missing in Turning thinking off section" % prov)
for tok in ["between_tools", "disabled", "minimal", "thinkingBudget"]:
    if tok not in text:
        fail("section does not mention " + tok)
if "think: false" not in text and not re.search(r"`think`\s*(=|:|to|as)?\s*`?false", text):
    fail("section does not mention think: false")
for tok in ["ai/examples/39-thinking-off.json", "THINKING_OFF_PROOF.md",
            "org.conductoross.conductor.ai.thinkingoff",
            "bash ai/scripts/prove-thinking-off.sh", "LLMThinkingOffTests"]:
    if tok not in text:
        fail("section does not contain " + tok)

# ---- ai/README.md ----
if "THINKING_OFF_PROOF.md" not in read("ai/README.md"):
    fail("ai/README.md does not link THINKING_OFF_PROOF.md")

# ---- script ----
try:
    r = subprocess.run(["bash", "-n", "ai/scripts/prove-thinking-off.sh"],
                       capture_output=True, text=True, timeout=30)
except Exception as e:
    fail("bash -n failed to run: %s" % e)
if r.returncode != 0:
    fail("ai/scripts/prove-thinking-off.sh missing or bad syntax: " + r.stderr.strip()[:200])

# ---- proof md ----
proof = read("ai/THINKING_OFF_PROOF.md")
if "1f0dfa96d" not in proof:
    fail("proof lacks base sha 1f0dfa96d")
if "| Test | Base (" not in proof:
    fail("proof lacks table header '| Test | Base ('")
if not re.search(r"^\s*PROOF: OK\s*$", proof, re.M):
    fail("proof lacks line 'PROOF: OK'")
tests = """AnthropicThinkingOffWireTest.none_sonnet5_sendsThinkingDisabled
AnthropicThinkingOffWireTest.none_sonnet55_sendsThinkingBetweenTools
AnthropicThinkingOffWireTest.none_haiku55_sendsThinkingDisabled
AnthropicThinkingOffWireTest.none_opus55_sendsLowEffortAndNoThinking
AnthropicThinkingOffWireTest.none_withThinkingTokenLimit_sonnet5_sendsThinkingDisabled
AnthropicThinkingOffWireTest.baseline_haiku45_none_sendsNoThinking
AnthropicThinkingOffWireTest.baseline_sonnet46_thinkingTokenLimit_sendsEnabledBudget
BedrockThinkingOffWireTest.none_sonnet55_sendsThinkingBetweenTools
BedrockThinkingOffWireTest.none_haiku55_sendsThinkingDisabled
BedrockThinkingOffWireTest.baseline_sonnet46_none_sendsNoThinking
OpenAIThinkingOffWireTest.none_gpt5mini_sendsMinimal
OpenAIThinkingOffWireTest.none_o4mini_sendsLow
OpenAIThinkingOffWireTest.none_gpt41mini_sendsNoEffort
OpenAIThinkingOffWireTest.none_azure_gpt5mini_sendsMinimal
OpenAIThinkingOffWireTest.baseline_gpt51_none_sendsNone
OpenAIThinkingOffWireTest.baseline_gpt5mini_high_sendsHigh
GeminiThinkingOffWireTest.none_gemini25flash_sendsThinkingBudgetZero
GeminiThinkingOffWireTest.none_gemini25pro_sendsThinkingBudget128
GeminiThinkingOffWireTest.none_gemini3flash_sendsThinkingLevelMinimal
GeminiThinkingOffWireTest.none_gemini3pro_sendsThinkingLevelLow
GeminiThinkingOffWireTest.baseline_gemini25flash_thinkingTokenLimit_sendsBudget
OllamaThinkingOffWireTest.none_qwen3_sendsThinkFalse
OllamaThinkingOffWireTest.baseline_qwen3_high_sendsNoThink""".split("\n")
assert len(tests) == 23
rows = [l for l in proof.split("\n") if l.strip().startswith("|")]
for t in tests:
    meth = t.split(".", 1)[1]
    cand = [l for l in rows if meth in l.split("|")[1]] if rows else []
    cand = [l for l in rows if len(l.split("|")) > 3 and meth in l.split("|")[1]]
    if not cand:
        fail("proof table has no row for " + t)
    cells = [c.strip() for c in cand[0].strip().strip("|").split("|")]
    if len(cells) < 3:
        fail("row for %s has fewer than 3 cells" % t)
    base, head = cells[1], cells[2]
    if meth.startswith("none_"):
        if "FAILED" not in base or "PASSED" not in head:
            fail("%s expected base FAILED / HEAD PASSED, got %s / %s" % (t, base, head))
    else:
        if "PASSED" not in base or "PASSED" not in head:
            fail("%s expected PASSED/PASSED, got %s / %s" % (t, base, head))
print("OK")
