import json
import sys


def fail(msg):
    print("FAIL: " + msg)
    sys.exit(1)


def load(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except Exception as e:
        fail("%s unreadable: %s" % (path, e))


def walk(tasks):
    """Yield every task, descending into fork branches, decision cases and loops."""
    for t in tasks or []:
        if not isinstance(t, dict):
            continue
        yield t
        for branch in t.get("forkTasks") or []:
            yield from walk(branch)
        for case in (t.get("decisionCases") or {}).values():
            yield from walk(case)
        yield from walk(t.get("defaultCase"))
        yield from walk(t.get("loopOver"))


def llm_tasks(tasks):
    return [t for t in walk(tasks) if t.get("type") == "LLM_CHAT_COMPLETE"]


def eff_none(t):
    v = (t.get("inputParameters") or {}).get("reasoningEffort")
    return isinstance(v, str) and v == "none"


def budget(t):
    v = (t.get("inputParameters") or {}).get("thinkingTokenLimit")
    if isinstance(v, bool):
        return 0
    if isinstance(v, (int, float)):
        return v
    if isinstance(v, str):
        try:
            return float(v)
        except ValueError:
            return 0
    return 0


p39 = "ai/examples/39-thinking-off.json"
w = load(p39)
if w.get("name") != "thinking_off_workflow":
    fail("%s name is %r, expected thinking_off_workflow" % (p39, w.get("name")))
ip = w.get("inputParameters") or []
for k in ("llmProvider", "model", "question"):
    if k not in ip:
        fail("%s inputParameters lacks %s (has %r)" % (p39, k, ip))
if not any(eff_none(t) for t in llm_tasks(w.get("tasks"))):
    fail("%s has no LLM_CHAT_COMPLETE with reasoningEffort \"none\"" % p39)

p40 = "ai/examples/40-thinking-on-vs-off.json"
w = load(p40)
if w.get("name") != "thinking_on_vs_off_workflow":
    fail("%s name is %r, expected thinking_on_vs_off_workflow" % (p40, w.get("name")))
tasks = w.get("tasks") or []
fork_idx = [i for i, t in enumerate(tasks) if t.get("type") == "FORK_JOIN"]
if not fork_idx:
    fail("%s has no top-level FORK_JOIN" % p40)
ok = False
for i in fork_idx:
    fork = tasks[i]
    branches = fork.get("forkTasks") or []
    if len(branches) < 2:
        continue
    llms = []
    for b in branches:
        llms.extend(llm_tasks(b))
    if not (any(eff_none(t) for t in llms) and any(budget(t) > 0 for t in llms)):
        continue
    if len(llms) < 2:
        continue
    joins = [t for t in tasks[i + 1:] if t.get("type") == "JOIN"]
    if not joins:
        fail("%s has no JOIN after the FORK_JOIN" % p40)
    on = joins[0].get("joinOn") or []
    ends = [b[-1].get("taskReferenceName") for b in branches if b]
    if not all(e in on for e in ends):
        fail("%s JOIN joinOn %r does not cover branch ends %r" % (p40, on, ends))
    ok = True
    break
if not ok:
    fail("%s FORK_JOIN lacks two LLM_CHAT_COMPLETE branches (one reasoningEffort none, one thinkingTokenLimit > 0)" % p40)

for doc in ("ai/examples/README.md", "docs/devguide/ai/llm-orchestration.md"):
    try:
        text = open(doc, encoding="utf-8").read()
    except Exception as e:
        fail("%s unreadable: %s" % (doc, e))
    for n in ("39-thinking-off.json", "40-thinking-on-vs-off.json"):
        if n not in text:
            fail("%s does not mention %s" % (doc, n))

print("OK")
