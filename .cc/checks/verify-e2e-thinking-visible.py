"""Can the live e2e test LLMThinkingOffTests detect an Anthropic model that thought?

The request asks for an "end to end test that proves this" (that reasoningEffort "none" turns
thinking off). LLMThinkingOffTests.anthropic_reasoningEffortNone_completesWithoutThinking claims
to check that thinking was off by asserting the task output's `reasoning` is blank and
`reasoningTokens` is null/0.

This check builds the exact LLM_CHAT_COMPLETE input the e2e test sends (parsed from its source),
runs it through the real LLMs.chatComplete entry point against a loopback fake Anthropic server
that answers WITH a thinking block (what a model that kept thinking returns), converts the
LLMResponse to the task output map the way the worker does, and applies the e2e test's own
predicate. If that predicate still says "thinking off", the e2e test cannot tell thinking from no
thinking and proves nothing: exit 1.
"""

import json
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
E2E = os.path.join(ROOT, "e2e/src/test/java/io/conductor/e2e/task/LLMThinkingOffTests.java")
PKG = "org.conductoross.conductor.ai.verifye2e"
CLS = "VerifyE2eThinkingVisibleTest"
TEST_DIR = os.path.join(ROOT, "ai/src/test/java", *PKG.split("."))
LOG_DIR = os.path.join(ROOT, ".cc-cache", "verify-e2e-thinking-visible")

JAVA = r'''
package __PKG__;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.LLMs;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.providers.anthropic.AnthropicConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

import com.netflix.conductor.common.metadata.tasks.Task;

import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;

class __CLS__ {
    private static final String REPLY =
            "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":["
                    + "{\"type\":\"thinking\",\"thinking\":\"5 plus 6 is 11.\",\"signature\":\"sig\"},"
                    + "{\"type\":\"text\",\"text\":\"11\"}],"
                    + "\"model\":\"m\",\"stop_reason\":\"end_turn\","
                    + "\"usage\":{\"input_tokens\":10,\"output_tokens\":40}}";

    @Test
    void e2ePredicateDetectsThinking() throws Exception {
        HttpServer server =
                HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext(
                "/",
                ex -> {
                    ex.getRequestBody().readAllBytes();
                    byte[] b = REPLY.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                    ex.close();
                });
        server.start();
        try {
            AnthropicConfiguration config =
                    new AnthropicConfiguration(
                            "test-key",
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            null, null, null, new OkHttpClient());
            AIModelProvider provider =
                    new AIModelProvider(List.of(config), new StandardEnvironment());
            LLMs llms = new LLMs(List.of(), null, provider, new OkHttpClient());

            ObjectMapper om = new ObjectMapper();
            Map<String, Object> in = om.readValue(__INPUT__, LinkedHashMap.class);
            ChatCompletion completion = om.convertValue(in, ChatCompletion.class);
            if (completion.getMessages() == null) completion.setMessages(new ArrayList<>());

            Task task = new Task();
            task.setTaskId("t");
            task.setWorkflowInstanceId("w");
            LLMResponse response = llms.chatComplete(task, completion);
            Map<?, ?> out = om.convertValue(response, Map.class);

            // The e2e test's own "thinking is off" predicate, verbatim in meaning.
            Object reasoning = out.get("reasoning");
            Object tokens = out.get("reasoningTokens");
            boolean e2eSaysThinkingOff =
                    (reasoning == null || reasoning.toString().isBlank())
                            && (tokens == null || ((Number) tokens).intValue() == 0);
            assertFalse(
                    e2eSaysThinkingOff,
                    "the model returned a thinking block, yet the e2e assertions on the task output"
                            + " (reasoning=" + reasoning + ", reasoningTokens=" + tokens
                            + ") would still pass: the e2e test cannot detect thinking");
        } finally {
            server.stop(0);
        }
    }
}
'''


def _e2e_input():
    src = open(E2E, encoding="utf-8").read()
    m = re.search(r'ANTHROPIC_MODEL\s*=\s*env\("[^"]+",\s*"([^"]+)"\)', src)
    model = m.group(1) if m else "claude-sonnet-5"
    body = src[src.index("private Task runNone("):]
    inputs = dict(re.findall(r'in\.put\("([^"]+)",\s*"((?:[^"\\]|\\.)*)"\)', body))
    inputs["llmProvider"] = "anthropic"
    inputs["model"] = model
    return inputs


def main():
    if not os.path.isfile(E2E):
        print("FAIL: e2e test LLMThinkingOffTests.java is missing")
        return 1
    inputs = _e2e_input()
    java_lit = json.dumps(json.dumps(inputs))
    src = JAVA.replace("__PKG__", PKG).replace("__CLS__", CLS).replace("__INPUT__", java_lit)
    os.makedirs(TEST_DIR, exist_ok=True)
    os.makedirs(LOG_DIR, exist_ok=True)
    path = os.path.join(TEST_DIR, CLS + ".java")
    results = os.path.join(ROOT, "ai/build/test-results/test", "TEST-%s.%s.xml" % (PKG, CLS))
    env = dict(os.environ)
    if os.path.isdir(os.path.join(ROOT, ".cc-cache/gradle")) and not env.get("GRADLE_USER_HOME"):
        env["GRADLE_USER_HOME"] = os.path.join(ROOT, ".cc-cache/gradle")
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write(src)
        if os.path.exists(results):
            os.remove(results)
        cmd = ["bash", "./gradlew", ":conductor-ai:test", "--tests", "%s.%s" % (PKG, CLS),
               "--offline", "--no-daemon", "--no-configuration-cache", "--continue"]
        with open(os.path.join(LOG_DIR, "gradle.log"), "w") as log:
            try:
                subprocess.run(cmd, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT,
                               timeout=540)
            except subprocess.TimeoutExpired:
                print("FAIL: gradle did not finish within 540 s")
                return 1
    finally:
        try:
            os.remove(path)
            shutil.rmtree(TEST_DIR, ignore_errors=True)
        except OSError:
            pass
    if not os.path.exists(results):
        print("FAIL: test did not run (see .cc-cache/verify-e2e-thinking-visible/gradle.log)")
        return 1
    tc = next(ET.parse(results).getroot().iter("testcase"))
    bad = tc.find("failure")
    if bad is None:
        bad = tc.find("error")
    if bad is None:
        print("PASS: the e2e test's task-output assertions detect a model that thought")
        return 0
    print("FAIL: " + (bad.get("message") or "").replace("\n", " ")[:400])
    return 1


if __name__ == "__main__":
    sys.exit(main())
