/*
 * Copyright 2025 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.List;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Helper for building JavaScript snippets for Conductor InlineTask scripts. All scripts are wrapped
 * in IIFEs: (function() { ... })()
 */
public class JavaScriptBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * JavaScript {@code toPlain(v)}: converts Java collection proxies to native JS values. GraalJS
     * serializes a Java List of Java Maps as {@code [{}, ...]}, and a Java List has no native array
     * methods, so call it on INLINE inputs before using them as JS data.
     */
    private static final String TO_PLAIN =
            "var toPlain=function(v){"
                    + " if(v==null||typeof v!=='object')return v;"
                    + " if(Array.isArray(v)){var nativeArray=[];for(var ai=0;ai<v.length;ai++)nativeArray.push(toPlain(v[ai]));return nativeArray;}"
                    + " if(v.entrySet){var obj={};var it=v.entrySet().iterator();while(it.hasNext()){var entry=it.next();obj[String(entry.getKey())]=toPlain(entry.getValue());}return obj;}"
                    + " if(v.size&&v.get){var javaArray=[];var count=Number(v.size());for(var li=0;li<count;li++)javaArray.push(toPlain(v.get(li)));return javaArray;}"
                    + " return v;"
                    + "};";

    /**
     * Output key of the task that applies the tool result guardrails of a turn: a map from tool
     * task reference name to the text that replaced its result (see {@link
     * #applyToolResultsScript()}). The history mapper shows the model these texts instead of the
     * tool outputs.
     */
    public static final String TOOL_RESULT_OVERRIDES = "_tool_result_overrides";

    /**
     * Output key of the task that resolves the tool calls of a turn: a map from the reference of
     * each tool call that a guardrail fixed to the arguments it ran with (see {@link
     * #resolveToolCallsScript()}). The history mapper shows the model these arguments instead of
     * the ones the model sent.
     */
    public static final String TOOL_CALL_OVERRIDES = "_tool_call_overrides";

    /**
     * Output key of the task that resolves the tool calls of a turn: a map from the reference of
     * each tool call that a guardrail blocked to the message that says why (see {@link
     * #resolveToolCallsScript()}). The history mapper shows the model this message as the result of
     * the call, and it does not show the arguments of the call.
     */
    public static final String BLOCKED_CALLS = "_blocked_calls";

    /**
     * Input key of an LLM call that must not get the conversation history: with {@code true}, the
     * history mapper sends only the call's own messages. An LLM guardrail judge sets it: in the
     * agent loop, the mapper otherwise adds the judge's earlier verdicts as assistant turns, and
     * the judge then judges the wrong text.
     */
    public static final String NO_HISTORY = "_no_history";

    /**
     * Input key of an agent's LLM call: the names of the tools that have a result guardrail. For a
     * failed attempt of such a tool, the history mapper gives the model {@link
     * #TOOL_FAILED_MESSAGE}, not the error text of the attempt: the result guardrail does not check
     * that text (decision D15 of specs/agent-guardrails/tool-guardrails.md).
     */
    public static final String RESULT_CHECKED_TOOLS = "_result_checked_tools";

    /** What the model gets for a failed attempt of a tool that has a result guardrail. */
    public static final String TOOL_FAILED_MESSAGE =
            "The tool call failed. A guardrail checks the results of this tool, so the error"
                    + " message is not shown.";

    /**
     * JavaScript {@code readVerdicts(group)}: reads the guardrail results of one tool and returns
     * {@code {blocked, fixers}}. {@code blocked} lists a reason for each guardrail that blocks:
     * {@code retry}, or any failed verdict that is not a {@code fix}, a human approval or a human
     * edit. {@code fixers} lists a reason for each {@code fix} and each human edit: their content
     * reaches the group through the pipeline ({@code group.content}, see {@link
     * #carryGuardrailContentScript()}). {@code blockedBy} and {@code fixedBy} give, for each
     * reason, the guardrail behind it: {@code {index, human}}, its index in the group and whether a
     * reviewer's edit fixed the content. The decision summary names the guardrails with them (see
     * {@link
     * org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent#DECISIONS}).
     */
    private static final String READ_VERDICTS =
            "function readVerdicts(group) {"
                    + "  var guards = group.guards || [];"
                    + "  var humans = group.humans || [];"
                    + "  var blocked = [], fixers = [], blockedBy = [], fixedBy = [];"
                    + "  for (var i = 0; i < guards.length; i++) {"
                    + "    var g = guards[i];"
                    + "    if (!g || g.passed !== false) continue;"
                    + "    var reason = (g.guardrail_name || ('guardrail ' + (i + 1)))"
                    + "      + (g.message ? ': ' + g.message : '');"
                    + "    if (g.on_fail === 'fix') { fixers.push(reason); fixedBy.push({index: i, human: false}); continue; }"
                    + "    if (g.on_fail === 'human') {"
                    + "      var review = humans[i] || {};"
                    + "      if (review.action === 'approve') continue;"
                    + "      if (review.action === 'edit' && review.result !== undefined && review.result !== null"
                    + "          && review.result !== '') { fixers.push(reason); fixedBy.push({index: i, human: true}); continue; }"
                    + "    }"
                    + "    blocked.push(reason);"
                    + "    blockedBy.push({index: i, human: false});"
                    + "  }"
                    + "  return {blocked: blocked, fixers: fixers, blockedBy: blockedBy, fixedBy: fixedBy};"
                    + "}";

    /**
     * JavaScript helpers for the results of a JOIN: {@code keysOfTool(joinOutput, calls, tool)}
     * gives the JOIN keys of the calls to {@code tool} (a dynamic task reference starts with the
     * reference of its call and {@code _}), and {@code resultText(entry)} gives the text of one
     * result, as the history mapper shows it to the model.
     */
    private static final String TOOL_RESULTS_JS =
            "function keysOfTool(joinOutput, calls, tool) {"
                    + "  var refs = [];"
                    + "  for (var c = 0; c < calls.length; c++) {"
                    + "    if (calls[c] && calls[c].name === tool) refs.push(String(calls[c].taskReferenceName || calls[c].name));"
                    + "  }"
                    + "  var keys = [];"
                    + "  for (var k in joinOutput) {"
                    + "    for (var r = 0; r < refs.length; r++) {"
                    + "      if (k === refs[r] || k.indexOf(refs[r] + '_') === 0) { keys.push(k); break; }"
                    + "    }"
                    + "  }"
                    + "  return keys;"
                    + "}"
                    + "function resultText(entry) {"
                    + "  var out = (entry && entry._agent_tool_output !== undefined) ? entry._agent_tool_output : entry;"
                    + "  if (typeof out === 'string') return out;"
                    + "  if (out && out.result !== undefined && out.result !== null)"
                    + "    return typeof out.result === 'string' ? out.result : JSON.stringify(out.result);"
                    + "  return JSON.stringify(out);"
                    + "}";

    /**
     * A tool result whose text is at most this many characters is copied into {@code
     * _last_tool_results}; a longer one stays only in its tool task's output.
     */
    public static final int TOOL_RESULT_INLINE_LIMIT = 1024;

    /** Key of a tool result rule: the tool whose result the rule reads. */
    public static final String TOOL_RESULT_RULE_TOOL_NAME = "toolName";

    /** Key of a tool result rule: the text the result must contain, ignoring case. */
    public static final String TOOL_RESULT_RULE_RESULT_CONTAINS = "resultContains";

    /** Key of a tool result entry: the tool that produced the result. */
    public static final String TOOL_RESULT_NAME = "name";

    /** Key of a tool result entry: the {@code resultContains} of each rule the result matched. */
    public static final String TOOL_RESULT_MATCHED = "matched";

    /** Convert a Java object to a JSON string suitable for embedding in JavaScript. */
    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new RuntimeException("Failed to serialize to JSON", e);
        }
    }

    /** Wrap a script body in an IIFE. */
    public static String iife(String body) {
        return "(function() {" + body + "})()";
    }

    /**
     * Validate a parsed-args instance against a tool's ``inputSchema``.
     *
     * <p>Closes the dg-review F3 finding: ``Generate.output_schema`` is a shape-hint string baked
     * into the LLM prompt, NOT a real schema, so without this validator a confused or adversarial
     * LLM could emit args of the wrong shape ({@code {"path": "/etc/passwd"}}) and have them flow
     * directly into the downstream SIMPLE worker. PAC now inserts a {@code v_<stepId>_<opIdx>}
     * INLINE that runs this validator between the parse INLINE and the tool task.
     *
     * <p>The script supports a Draft-07 subset:
     *
     * <ul>
     *   <li>{@code type} — object/string/number/integer/boolean/array/null (including union via
     *       array of types)
     *   <li>{@code required} — list of required property names on objects
     *   <li>{@code properties} — recursive schema per property
     *   <li>{@code additionalProperties} — boolean only ({@code false} rejects unknown keys;
     *       default {@code true})
     *   <li>{@code enum} — value must equal one of the listed members
     *   <li>{@code pattern} — regex test on strings
     *   <li>{@code minLength}/{@code maxLength} on strings
     *   <li>{@code minimum}/{@code maximum} on numbers
     *   <li>{@code items} — recursive schema for array elements
     *   <li>{@code minItems}/{@code maxItems} on arrays
     * </ul>
     *
     * <p>Input contract: ``$.parsed`` is the parse INLINE's output (either the parsed args object
     * OR ``{__parse_error: true, ...}`` when parsing failed). ``$.schema`` is the tool's input
     * schema. The script passes ``__parse_error`` through unchanged (so the downstream parseGate
     * sees a single error sentinel for either parse or schema failure) and otherwise either returns
     * the parsed object as-is (validation passed) or sets ``{__parse_error: true, reason: "schema:
     * <details>"}``.
     */
    public static String schemaValidatorScript() {
        return iife(
                // Walk a GraalJS-side Java Map / List value to a JS-native
                // object so JSON-Schema introspection works without the
                // Map keyset weirdness that bit the AML INLINEs.
                "function toJS(v) {"
                        + "  if (v === null || v === undefined) return v;"
                        + "  if (typeof v !== 'object') return v;"
                        + "  if (typeof v.keySet === 'function' && typeof v.get === 'function') {"
                        + "    var out = {}; var it = v.keySet().iterator();"
                        + "    while (it.hasNext()) { var k = it.next(); out[String(k)] = toJS(v.get(k)); }"
                        + "    return out;"
                        + "  }"
                        + "  if (typeof v.iterator === 'function' && typeof v.size === 'function'"
                        + "      && typeof v.keySet !== 'function') {"
                        + "    var arr = []; var lit = v.iterator();"
                        + "    while (lit.hasNext()) arr.push(toJS(lit.next()));"
                        + "    return arr;"
                        + "  }"
                        + "  if (Array.isArray(v)) return v.map(toJS);"
                        + "  var keys = Object.keys(v); var o2 = {};"
                        + "  for (var i = 0; i < keys.length; i++) o2[keys[i]] = toJS(v[keys[i]]);"
                        + "  return o2;"
                        + "}"
                        + "function jsType(v) {"
                        + "  if (v === null) return 'null';"
                        + "  if (Array.isArray(v)) return 'array';"
                        + "  var t = typeof v;"
                        + "  if (t === 'number') return Number.isInteger(v) ? 'integer' : 'number';"
                        + "  return t;"
                        + "}"
                        + "function typeMatches(declared, actual) {"
                        + "  if (declared === undefined || declared === null) return true;"
                        + "  if (Array.isArray(declared)) {"
                        + "    for (var i = 0; i < declared.length; i++) {"
                        + "      if (typeMatches(declared[i], actual)) return true;"
                        + "    }"
                        + "    return false;"
                        + "  }"
                        + "  if (declared === 'number') return actual === 'number' || actual === 'integer';"
                        + "  return declared === actual;"
                        + "}"
                        + "function validate(instance, schema, path, errs) {"
                        + "  if (schema === null || schema === undefined) return;"
                        + "  if (typeof schema !== 'object') return;"
                        + "  var actual = jsType(instance);"
                        + "  if (schema.type !== undefined && !typeMatches(schema.type, actual)) {"
                        + "    errs.push(path + ': type ' + JSON.stringify(schema.type) + ' expected, got ' + actual);"
                        + "    return;"
                        + "  }"
                        + "  if (Array.isArray(schema.enum)) {"
                        + "    var found = false;"
                        + "    for (var i = 0; i < schema.enum.length; i++) {"
                        + "      if (JSON.stringify(schema.enum[i]) === JSON.stringify(instance)) { found = true; break; }"
                        + "    }"
                        + "    if (!found) errs.push(path + ': not in enum ' + JSON.stringify(schema.enum));"
                        + "  }"
                        + "  if (actual === 'string') {"
                        + "    if (typeof schema.minLength === 'number' && instance.length < schema.minLength)"
                        + "      errs.push(path + ': length ' + instance.length + ' < minLength ' + schema.minLength);"
                        + "    if (typeof schema.maxLength === 'number' && instance.length > schema.maxLength)"
                        + "      errs.push(path + ': length ' + instance.length + ' > maxLength ' + schema.maxLength);"
                        + "    if (typeof schema.pattern === 'string') {"
                        + "      try { if (!(new RegExp(schema.pattern)).test(instance))"
                        + "        errs.push(path + ': string does not match pattern ' + JSON.stringify(schema.pattern));"
                        + "      } catch(e) {}"
                        + "    }"
                        + "  }"
                        + "  if (actual === 'number' || actual === 'integer') {"
                        + "    if (typeof schema.minimum === 'number' && instance < schema.minimum)"
                        + "      errs.push(path + ': ' + instance + ' < minimum ' + schema.minimum);"
                        + "    if (typeof schema.maximum === 'number' && instance > schema.maximum)"
                        + "      errs.push(path + ': ' + instance + ' > maximum ' + schema.maximum);"
                        + "  }"
                        + "  if (actual === 'object' && schema.properties && typeof schema.properties === 'object') {"
                        + "    if (Array.isArray(schema.required)) {"
                        + "      for (var ri = 0; ri < schema.required.length; ri++) {"
                        + "        var req = schema.required[ri];"
                        + "        if (instance[req] === undefined) errs.push(path + ': missing required property \\'' + req + '\\'');"
                        + "      }"
                        + "    }"
                        + "    var keys = Object.keys(instance);"
                        + "    for (var ki = 0; ki < keys.length; ki++) {"
                        + "      var k = keys[ki];"
                        + "      if (schema.properties[k] !== undefined) {"
                        + "        validate(instance[k], schema.properties[k], path + '/' + k, errs);"
                        + "      } else if (schema.additionalProperties === false) {"
                        + "        errs.push(path + ': unexpected property \\'' + k + '\\' (additionalProperties: false)');"
                        + "      }"
                        + "    }"
                        + "  }"
                        + "  if (actual === 'array') {"
                        + "    if (typeof schema.minItems === 'number' && instance.length < schema.minItems)"
                        + "      errs.push(path + ': ' + instance.length + ' items < minItems ' + schema.minItems);"
                        + "    if (typeof schema.maxItems === 'number' && instance.length > schema.maxItems)"
                        + "      errs.push(path + ': ' + instance.length + ' items > maxItems ' + schema.maxItems);"
                        + "    if (schema.items && typeof schema.items === 'object') {"
                        + "      for (var ai = 0; ai < instance.length; ai++) {"
                        + "        validate(instance[ai], schema.items, path + '[' + ai + ']', errs);"
                        + "      }"
                        + "    }"
                        + "  }"
                        + "}"
                        // Entry point — pass parse errors through; otherwise
                        // validate ``parsed`` against ``schema`` and emit a
                        // schema-error sentinel on failure.
                        + "var parsed = toJS($.parsed);"
                        + "if (parsed && parsed.__parse_error === true) return parsed;"
                        + "var schema = toJS($.schema);"
                        + "if (!schema || typeof schema !== 'object') return parsed;"
                        + "var errs = []; validate(parsed, schema, '', errs);"
                        + "if (errs.length > 0) {"
                        + "  return {__parse_error: true, reason: 'schema: ' + errs.join('; ')};"
                        + "}"
                        + "return parsed;");
    }

    /**
     * Parse an LLM's text output into a JSON object, with a structured ``__parse_error`` sentinel
     * on failure that the downstream parseGate SWITCH consumes.
     *
     * <p>Input contract: {@code $.llmOut} is the planner LLM's raw output (either an already-parsed
     * Map from JSON-mode or a string).
     *
     * <p>Returns either the parsed object or: {@code {__parse_error: true, reason: '...'}}.
     *
     * <p>Used by every PAC ``generate`` op (PAC compiles to LLM_CHAT_COMPLETE → parse INLINE →
     * SWITCH). /dg #10 extracted it from a string-literal inside ``PlanAndCompileTask.java`` into
     * this method so quoting bugs don't break every plan one typo away.
     */
    public static String parseLlmOutputScript() {
        return "(function(){ var r = $.llmOut; if (r == null || r === '')"
                + " return {__parse_error: true, reason: 'empty LLM output'};"
                + " try { var p = typeof r === 'string' ? JSON.parse(r) : r;"
                + " if (!p || typeof p !== 'object' || Object.keys(p).length === 0)"
                + " return {__parse_error: true, reason: 'empty JSON object'};"
                + " return p; } catch(e) { return {__parse_error: true, reason: 'JSON parse: ' + e.message}; } })()";
    }

    /**
     * Build the planner-context aggregator script.
     *
     * <p>Input contract: {@code $.entries} is a list of per-entry descriptors produced by {@code
     * MultiAgentCompiler.emitPlannerContextBuilder}. Each entry is either:
     *
     * <ul>
     *   <li>{@code {type: 'text', text: <literal>}} — inlined verbatim.
     *   <li>{@code {type: 'url', url, body, statusCode, required, maxBytes}} — the {@code body} and
     *       {@code statusCode} fields are Conductor templates that have already been resolved to
     *       the HTTP fetch output by the time the INLINE script runs.
     * </ul>
     *
     * <p>The script:
     *
     * <ul>
     *   <li>Coerces non-string bodies (JSON-parsed Maps) to strings via {@code JSON.stringify} —
     *       the planner gets text, not a Java Map.
     *   <li>Truncates each body at {@code maxBytes} with a {@code [doc truncated]} marker.
     *   <li>For non-{@code required=false} URLs whose fetch failed (non-2xx status or missing
     *       body), substitutes {@code [doc unavailable]} so the planner sees an explicit gap
     *       instead of silent omission.
     *   <li>Returns {@code {result: <concatenated markdown>}}.
     * </ul>
     */
    public static String plannerContextBuilderScript() {
        return iife(
                // Reuse the toJS walker pattern from schemaValidatorScript —
                // Conductor hands us Java Map/List values whose .keySet /
                // .iterator behave differently than native JS objects.
                "function toJS(v) {"
                        + "  if (v === null || v === undefined) return v;"
                        + "  if (typeof v !== 'object') return v;"
                        + "  if (typeof v.keySet === 'function' && typeof v.get === 'function') {"
                        + "    var out = {}; var it = v.keySet().iterator();"
                        + "    while (it.hasNext()) { var k = it.next(); out[String(k)] = toJS(v.get(k)); }"
                        + "    return out;"
                        + "  }"
                        + "  if (typeof v.iterator === 'function' && typeof v.size === 'function'"
                        + "      && typeof v.keySet !== 'function') {"
                        + "    var arr = []; var lit = v.iterator();"
                        + "    while (lit.hasNext()) arr.push(toJS(lit.next()));"
                        + "    return arr;"
                        + "  }"
                        + "  return v;"
                        + "}"
                        + "function stringify(b) {"
                        + "  if (b === null || b === undefined) return '';"
                        + "  if (typeof b === 'string') return b;"
                        + "  try { return JSON.stringify(b); } catch (e) { return String(b); }"
                        + "}"
                        + "var entries = toJS($.entries) || [];"
                        + "var parts = [];"
                        + "for (var i = 0; i < entries.length; i++) {"
                        + "  var e = entries[i];"
                        + "  if (!e) continue;"
                        + "  if (e.type === 'text') {"
                        + "    if (e.text == null) continue;"
                        + "    parts.push('### Inline note ' + (i+1) + '\\n' + e.text);"
                        + "    continue;"
                        + "  }"
                        + "  if (e.type === 'url') {"
                        + "    var url = e.url || ('doc ' + (i+1));"
                        + "    var status = e.statusCode;"
                        + "    var rawBody = e.body;"
                        // statusCode is a JS Number when set, but Conductor
                        // can leave it as the literal template string when
                        // the underlying HTTP task didn't run (optional
                        // task skipped). Detect both shapes.
                        + "    var statusOk = (status == null) || "
                        + "        (typeof status === 'number' && status >= 200 && status < 300);"
                        // ``$ + {`` is split across two literals so the JS
                        // source string we hand Conductor doesn't itself
                        // contain ``${``. Conductor's ParametersUtils scans
                        // ALL input-parameter values for ``${path}`` and
                        // interpolates them — it doesn't understand JS
                        // quoting, so a literal ``${`` inside our script
                        // would be eaten at task-dispatch time, breaking
                        // the script. Defer the concat to JS runtime.
                        + "    var TPL_OPEN = '$' + '{';"
                        + "    var unresolvedTpl = typeof status === 'string' && status.indexOf(TPL_OPEN) === 0;"
                        + "    if (unresolvedTpl) {"
                        + "      parts.push('### ' + url + '\\n[doc unavailable]');"
                        + "      continue;"
                        + "    }"
                        + "    if (!statusOk) {"
                        + "      if (e.required === false) {"
                        + "        parts.push('### ' + url + '\\n[doc unavailable]');"
                        + "      } else {"
                        + "        parts.push('### ' + url + '\\n[doc fetch failed status=' + status + ']');"
                        + "      }"
                        + "      continue;"
                        + "    }"
                        + "    var body = stringify(rawBody);"
                        // Same ``${`` avoidance — match the unresolved-template
                        // string ``${body}`` by building it at JS runtime.
                        + "    if (!body || body === TPL_OPEN + 'body}') {"
                        + "      parts.push('### ' + url + '\\n[doc unavailable]');"
                        + "      continue;"
                        + "    }"
                        + "    var max = (typeof e.maxBytes === 'number') ? e.maxBytes : 16384;"
                        + "    var truncated = false;"
                        + "    if (body.length > max) {"
                        + "      body = body.substring(0, max);"
                        + "      truncated = true;"
                        + "    }"
                        + "    parts.push('### ' + url + '\\n' + body + (truncated ? '\\n[doc truncated]' : ''));"
                        + "  }"
                        + "}"
                        // Return the joined string directly — Conductor's
                        // INLINE wraps the script's return value as
                        // ``outputData = {result: <return>}`` automatically.
                        // Returning ``{result: …}`` from the script would
                        // produce a double-nested ``output.result.result``.
                        + "return parts.join('\\n\\n');");
    }

    /** Characters of context on each side of the match in the excerpt of a regex verdict. */
    public static final int REGEX_EXCERPT_CONTEXT = 80;

    /** The longest excerpt of a regex verdict, with its masks and its {@code ...}. */
    public static final int REGEX_EXCERPT_MAX = 200;

    /** Characters of the text in the excerpt of a failed {@code allow} check. */
    public static final int REGEX_EXCERPT_ALLOW = 160;

    /**
     * The most matches of one pattern that the excerpt looks at before its end. With more, the
     * excerpt gives the masked match only: a match that it did not look at could show unmasked.
     */
    static final int REGEX_EXCERPT_MATCH_LIMIT = 10000;

    /**
     * JavaScript {@code regexExcerpt(text, patterns)}: where the first of the block {@code
     * patterns} that matches {@code text} matches it (CCOR-13900). Returns {@code {pattern, at,
     * length, excerpt}}: the index of the pattern, and the index and the length of its first match.
     * {@code excerpt} is the text from {@link #REGEX_EXCERPT_CONTEXT} characters before the match
     * to as many after it, with each match of each pattern in it masked as {@code [match: <length>
     * chars]}, the match itself too. A match that runs over the edge of the context is masked
     * whole. {@code ...} marks text before or after the excerpt. The excerpt is cut to {@link
     * #REGEX_EXCERPT_MAX} characters at most; a mask is never cut.
     *
     * <p>It matches with the same engine as the check: a match in Java could differ (lookbehind,
     * flags, Unicode classes).
     */
    private static final String REGEX_EXCERPT_JS =
            "function regexExcerpt(text, patterns) {"
                    + "  function mask(length) { return '[match: ' + length + ' chars]'; }"
                    + "  var primary = null;"
                    + "  for (var p = 0; p < patterns.length && primary === null; p++) {"
                    + "    var first = new RegExp(patterns[p]).exec(text);"
                    + "    if (first !== null) primary = {pattern: p, at: first.index, length: first[0].length};"
                    + "  }"
                    + "  if (primary === null) return {pattern: null, excerpt: ''};"
                    + "  var start = Math.max(0, primary.at - "
                    + REGEX_EXCERPT_CONTEXT
                    + ");"
                    + "  var end = Math.min(text.length, primary.at + primary.length + "
                    + REGEX_EXCERPT_CONTEXT
                    + ");"
                    + "  var spans = [[primary.at, primary.at + primary.length]];"
                    + "  for (var q = 0; q < patterns.length; q++) {"
                    + "    var re = new RegExp(patterns[q], 'g'), found, n = 0;"
                    + "    while ((found = re.exec(text)) !== null && found.index < end) {"
                    + "      if (++n > "
                    + REGEX_EXCERPT_MATCH_LIMIT
                    + ") {"
                    + "        return {pattern: primary.pattern, at: primary.at, length: primary.length,"
                    + "                excerpt: (primary.at > 0 ? '...' : '') + mask(primary.length)"
                    + "                  + (primary.at + primary.length < text.length ? '...' : '')};"
                    + "      }"
                    + "      if (found[0].length === 0) { re.lastIndex++; continue; }"
                    + "      if (found.index + found[0].length > start) spans.push([found.index, found.index + found[0].length]);"
                    + "    }"
                    + "  }"
                    + "  spans.sort(function(a, b) { return a[0] - b[0] || a[1] - b[1]; });"
                    + "  var merged = [];"
                    + "  for (var s = 0; s < spans.length; s++) {"
                    + "    var last = merged[merged.length - 1];"
                    + "    if (last && spans[s][0] <= last[1]) { if (spans[s][1] > last[1]) last[1] = spans[s][1]; }"
                    + "    else merged.push([spans[s][0], spans[s][1]]);"
                    + "  }"
                    + "  var tokens = [], pos = start, pi = -1;"
                    + "  for (var k = 0; k < merged.length; k++) {"
                    + "    var sp = merged[k];"
                    + "    var isPrimary = sp[0] <= primary.at && primary.at + primary.length <= sp[1];"
                    + "    if (!isPrimary && (sp[1] <= start || sp[0] >= end)) continue;"
                    + "    if (sp[0] > pos) tokens.push({text: text.substring(pos, sp[0])});"
                    + "    if (isPrimary) pi = tokens.length;"
                    + "    tokens.push({from: sp[0], to: sp[1]});"
                    + "    pos = Math.max(pos, sp[1]);"
                    + "  }"
                    + "  if (pos < end) tokens.push({text: text.substring(pos, end)});"
                    + "  function shown(t) { return t.text !== undefined ? t.text : mask(t.to - t.from); }"
                    + "  var head = tokens[0], tail = tokens[tokens.length - 1];"
                    + "  var lead = head.text !== undefined ? start > 0 : head.from > 0;"
                    + "  var trail = tail.text !== undefined ? end < text.length : tail.to < text.length;"
                    + "  function size() {"
                    + "    var n = (lead ? 3 : 0) + (trail ? 3 : 0);"
                    + "    for (var i = 0; i < tokens.length; i++) n += shown(tokens[i]).length;"
                    + "    return n;"
                    + "  }"
                    + "  while (size() > "
                    + REGEX_EXCERPT_MAX
                    + ") {"
                    + "    var excess = size() - "
                    + REGEX_EXCERPT_MAX
                    + ";"
                    + "    var before = 0, after = 0;"
                    + "    for (var b = 0; b < pi; b++) before += shown(tokens[b]).length;"
                    + "    for (var a = pi + 1; a < tokens.length; a++) after += shown(tokens[a]).length;"
                    + "    if (before === 0 && after === 0) break;"
                    + "    if (before >= after) {"
                    + "      lead = true;"
                    + "      if (tokens[0].text !== undefined && tokens[0].text.length > excess)"
                    + "        tokens[0].text = tokens[0].text.substring(excess);"
                    + "      else { tokens.shift(); pi--; }"
                    + "    } else {"
                    + "      trail = true;"
                    + "      var lt = tokens[tokens.length - 1];"
                    + "      if (lt.text !== undefined && lt.text.length > excess)"
                    + "        lt.text = lt.text.substring(0, lt.text.length - excess);"
                    + "      else tokens.pop();"
                    + "    }"
                    + "  }"
                    + "  var parts = [];"
                    + "  for (var r = 0; r < tokens.length; r++) parts.push(shown(tokens[r]));"
                    + "  return {pattern: primary.pattern, at: primary.at, length: primary.length,"
                    + "          excerpt: (lead ? '...' : '') + parts.join('') + (trail ? '...' : '')};"
                    + "}";

    /**
     * Build the regex guardrail JavaScript.
     *
     * <p>A failed verdict has {@code match}: where the check failed, for the execution record
     * (CCOR-13900). In {@code block} mode it is {@code regexExcerpt} ({@link #REGEX_EXCERPT_JS});
     * in {@code allow} mode, where nothing matched, {@code {pattern: null, excerpt}} with the first
     * {@link #REGEX_EXCERPT_ALLOW} characters of the text. The model never gets {@code match}: the
     * retry feedback, the routing and the decision scripts read the other fields of the verdict
     * only. A passing verdict has no {@code match}.
     */
    public static String regexGuardrailScript(
            String patternsJson,
            String mode,
            String onFail,
            String message,
            int maxRetries,
            String guardrailName) {
        String messageJs = toJson(message);
        String nameJs = toJson(guardrailName);

        return iife(
                // A tool-call turn is legally empty (output.result is []), so an output
                // guardrail must not judge it. When toolCalls is bound (output guardrails only)
                // and non-empty, short-circuit to a pass before evaluating content. Tool-level
                // guardrails do not bind toolCalls, so this is a no-op for them.
                "  var __toolCalls = $.toolCalls;"
                        + "  if (__toolCalls && __toolCalls.length > 0) {"
                        + "    return {passed: true, message: '', on_fail: 'pass',"
                        + "            fixed_output: null, guardrail_name: '', should_continue: false,"
                        + "            checked_chars: 0};"
                        + "  }"
                        + "  var content = $.content;"
                        // An answer that is valid JSON arrives parsed (a Java Map or List). Test
                        // its JSON text: a RegExp tests an object as "[object Object]".
                        + TO_PLAIN
                        + "  if (content != null && typeof content !== 'string') {"
                        + "    try { content = JSON.stringify(toPlain(content)); }"
                        + "    catch (e) { content = String(content); }"
                        + "  }"
                        // How much text the guardrail tested: a guardrail that reads its content
                        // by reference does not store it (CCOR-13900).
                        + "  var checked_chars = content == null ? 0 : String(content).length;"
                        + "  var iteration = $.iteration;"
                        + "  var patterns = "
                        + patternsJson
                        + ";"
                        + "  var mode = "
                        + toJson(mode)
                        + ";"
                        + "  var on_fail = "
                        + toJson(onFail)
                        + ";"
                        + "  var message = "
                        + messageJs
                        + ";"
                        + "  var max_retries = "
                        + maxRetries
                        + ";"
                        + "  var guardrail_name = "
                        + nameJs
                        + ";"
                        + "  var matched = false;"
                        + "  for (var i = 0; i < patterns.length; i++) {"
                        + "    if (new RegExp(patterns[i]).test(content)) { matched = true; break; }"
                        + "  }"
                        + "  var failed = (mode === 'block' && matched) || (mode === 'allow' && !matched);"
                        + "  if (!failed) {"
                        + "    return {passed: true, message: '', on_fail: 'pass',"
                        + "            fixed_output: null, guardrail_name: '', should_continue: false,"
                        + "            checked_chars: checked_chars};"
                        + "  }"
                        + REGEX_EXCERPT_JS
                        + "  var text = String(content);"
                        + "  var match = mode === 'block' ? regexExcerpt(text, patterns)"
                        + "    : {pattern: null, excerpt: text.length > "
                        + REGEX_EXCERPT_ALLOW
                        + " ? text.substring(0, "
                        + REGEX_EXCERPT_ALLOW
                        + ") + '...' : text};"
                        + "  var actual_fail = on_fail;"
                        + "  if (on_fail === 'retry' && iteration >= max_retries) actual_fail = 'raise';"
                        + "  if (on_fail === 'fix') actual_fail = 'raise';"
                        + "  return {passed: false, message: message, on_fail: actual_fail,"
                        + "          fixed_output: null, guardrail_name: guardrail_name,"
                        + "          should_continue: actual_fail === 'retry',"
                        + "          checked_chars: checked_chars, match: match};");
    }

    /** Build the LLM guardrail parser JavaScript. */
    public static String llmGuardrailParserScript(
            String onFail, int maxRetries, String guardrailName) {
        return llmGuardrailParserScript(onFail, maxRetries, guardrailName, null);
    }

    /**
     * Build the LLM guardrail parser JavaScript. A non-null {@code failMessage} is the message of a
     * failed check, in place of the judge's reason, which moves to {@code judge_reason}. The server
     * shows the message to the model, and a judge can quote the content it rejected in its reason:
     * for a tool result, that is content the model must not see.
     *
     * <p>Only a {@code passed} that is the boolean {@code true} is a pass. A judge reply that is
     * not an object, or whose {@code passed} is not {@code true} or {@code false} (for example the
     * text {@code "false"}), has no verdict: it fails and follows {@code on_fail}, as an
     * unparseable reply does. Unlike a custom guardrail without a verdict (decision D10 of
     * specs/agent-guardrails/tool-guardrails.md), it does not raise at once: the next judge call
     * can give a verdict.
     */
    public static String llmGuardrailParserScript(
            String onFail, int maxRetries, String guardrailName, String failMessage) {
        return iife(
                // Skip judging tool-call turns (output.result is empty). Mirrors the regex
                // guardrail short-circuit; toolCalls is only bound for output guardrails.
                "  var __toolCalls = $.toolCalls;"
                        + "  if (__toolCalls && __toolCalls.length > 0) {"
                        + "    return {passed: true, message: '', on_fail: 'pass',"
                        + "            fixed_output: null, guardrail_name: '', should_continue: false};"
                        + "  }"
                        + "  var raw = $.llm_result;"
                        + "  var iteration = $.iteration;"
                        + "  var on_fail_mode = "
                        + toJson(onFail)
                        + ";"
                        + "  var max_retries = "
                        + maxRetries
                        + ";"
                        + "  var guardrail_name = "
                        + toJson(guardrailName)
                        + ";"
                        + "  var data;"
                        + "  try { data = typeof raw === 'string' ? JSON.parse(raw) : raw; }"
                        + "  catch(e) { data = {passed: false, reason: 'Unparseable LLM response'}; }"
                        + "  if (data == null || typeof data !== 'object') {"
                        + "    data = {passed: false, reason: 'Unparseable LLM response'};"
                        + "  }"
                        + "  if (typeof data.passed !== 'boolean') {"
                        + "    data = {passed: false, reason: (guardrail_name || 'guardrail')"
                        + "        + ' returned no verdict: its passed field is not true or false'};"
                        + "  }"
                        + "  if (data.passed === true) {"
                        + "    return {passed: true, message: '', on_fail: 'pass',"
                        + "            fixed_output: null, guardrail_name: '', should_continue: false};"
                        + "  }"
                        + "  var actual_fail = on_fail_mode;"
                        + "  if (on_fail_mode === 'retry' && iteration >= max_retries) actual_fail = 'raise';"
                        + "  if (on_fail_mode === 'fix') actual_fail = 'raise';"
                        + "  var reason = data.reason || data.message || 'LLM guardrail failed';"
                        + "  var fail_message = "
                        + toJson(failMessage)
                        + ";"
                        + "  return {passed: false, message: fail_message === null ? reason : fail_message,"
                        + "          judge_reason: reason, on_fail: actual_fail, fixed_output: null,"
                        + "          guardrail_name: guardrail_name, should_continue: actual_fail === 'retry'};");
    }

    /**
     * Build JavaScript that formats tool call inputs into a readable string for guardrail
     * evaluation.
     *
     * <p>Input: {@code $.tool_calls} — array of {@code {name, input}} objects — and {@code $.tool},
     * an optional tool name: when it is set, only the calls of that tool are formatted. Output:
     * {@code {formatted: "Tool: name\nArguments: {...}\n---\n...", count: N}}
     *
     * <p>The calls go through {@code toPlain}: with the restricted host access of the server,
     * {@code JSON.stringify} writes a nested Java map as {@code {}}, so a guardrail would not see
     * nested arguments.
     */
    public static String formatToolCallsScript() {
        return iife(
                TO_PLAIN
                        + "  var tcs = toPlain($.tool_calls) || [];"
                        + "  var lines = [];"
                        + "  var count = 0;"
                        + "  for (var i = 0; i < tcs.length; i++) {"
                        + "    var tc = tcs[i];"
                        + "    if ($.tool && tc.name != $.tool) continue;"
                        + "    count++;"
                        + "    var args = tc.inputParameters || tc.input || {};"
                        + "    var cleaned = {};"
                        + "    for (var k in args) { if (k !== 'method') cleaned[k] = args[k]; }"
                        + "    lines.push('Tool: ' + tc.name);"
                        + "    lines.push('Arguments: ' + JSON.stringify(cleaned));"
                        + "    lines.push('---');"
                        + "  }"
                        + "  return {formatted: lines.join('\\n'), count: count};");
    }

    /**
     * The content that the next guardrail of a tool checks: guardrails of one tool run as a
     * pipeline (rule T3 of specs/agent-guardrails/tool-guardrails.md).
     *
     * <p>Input: {@code $.content} and {@code $.changed} (the content that this guardrail checked,
     * and whether a guardrail before it changed it), {@code $.verdict} (the result of this
     * guardrail) and {@code $.human} (its human review result, or an empty value). A {@code fix}
     * passes on its {@code fixed_output}, a human edit passes on the edited text, and every other
     * verdict passes on the content unchanged. Output: {@code {content, changed}}.
     */
    public static String carryGuardrailContentScript() {
        return iife(
                TO_PLAIN
                        + "  var content = $.content;"
                        + "  var changed = $.changed === true;"
                        + "  var v = toPlain($.verdict);"
                        + "  var review = toPlain($.human);"
                        + "  function toText(x) { return typeof x === 'string' ? x : JSON.stringify(x); }"
                        + "  if (v && v.passed === false) {"
                        + "    if (v.on_fail === 'fix' && v.fixed_output !== null && v.fixed_output !== undefined) {"
                        + "      content = toText(v.fixed_output); changed = true;"
                        + "    } else if (v.on_fail === 'human' && review && review.action === 'edit'"
                        + "        && review.result !== null && review.result !== undefined && review.result !== '') {"
                        + "      content = toText(review.result); changed = true;"
                        + "    }"
                        + "  }"
                        + "  return {content: content, changed: changed};");
    }

    /** Build the guardrail retry feedback JavaScript. */
    public static String guardrailRetryScript() {
        return iife(
                "  return {result: '[Output validation failed: '"
                        + "    + $.guardrail_message"
                        + "    + '. Please revise your response.]'};");
    }

    /**
     * The retry count of a guardrail as a number: {@code $.retries}, or 0 when the guardrail has
     * not retried yet (its workflow variable is unset).
     */
    public static String guardrailRetriesScript() {
        return iife("  var r = Number($.retries);" + "  return isNaN(r) ? 0 : r;");
    }

    /** The retry count of a guardrail plus one: the count after this retry. */
    public static String guardrailRetriesUpScript() {
        return iife("  var r = Number($.retries);" + "  return (isNaN(r) ? 0 : r) + 1;");
    }

    /**
     * The dispatch branch of a workflow tool or a companion tool, shared by the static and the
     * dynamic dispatch script. The agent tool config entry carries the task type and, for a
     * workflow tool, the call inputs; only the LLM's own arguments reach a started workflow, under
     * {@code workflowInput}.
     */
    private static String workflowToolDispatchBranch() {
        return "    } else if (agentToolCfg[n] && agentToolCfg[n].taskType) {"
                // The LLM layer adds the tool name as 'method'; it is not an LLM argument.
                + "      var wc = agentToolCfg[n]; var wp = _plain(tc.inputParameters); var wa = {};"
                + "      for (var wk in wp) { if (wk !== 'method') wa[wk] = wp[wk]; }"
                + "      t.type = wc.taskType; t.name = wc.taskType.toLowerCase();"
                + "      if (wc.taskType === 'AGENT_WORKFLOW_TOOL') {"
                + "        t.inputParameters = {workflowInput: wa};"
                + "        for (var ck in wc) { if (ck !== 'taskType') t.inputParameters[ck] = wc[ck]; }"
                + "      } else {"
                // The companion tasks read only their own keys from the LLM's arguments.
                + "        t.inputParameters = wa;"
                + "      }"
                // A retry of the call task would start the workflow again.
                + "      t.retryCount = 0;"
                // Inline definition: the system task needs no registered task definition, as for
                // the statically compiled token check.
                + "      t.taskDefinition = {name: t.name, retryCount: 0};"
                // The dynamic script sets no tool name for other tools; these set it in both
                // scripts, so tool call events name the tool.
                + "      t.inputParameters._agent_tool_name = n;";
    }

    /** The reminder of the workflow tool end-of-run check, as an LLM-style result. */
    public static String workflowReminderScript() {
        return iife("  return {result: $.message};");
    }

    /** Build the guardrail fix pass-through JavaScript. */
    public static String guardrailFixScript() {
        return "(function() { return {result: $.fixed_output}; })()";
    }

    /**
     * Decide which tool calls run after the tool guardrails of a turn.
     *
     * <p>Input: {@code $.toolCalls} (the calls of the model) and {@code $.groups}, one group for
     * each tool with call guardrails: {@code {tool, guards, humans, content, changed}}. {@code
     * guards} holds the result of each guardrail of the tool, in order. {@code humans} holds, for
     * each guardrail, its human review result {@code {action, result, reason}}, or an empty value.
     * {@code content} and {@code changed} are the formatted calls after the last guardrail, and
     * whether a guardrail changed them (see {@link #carryGuardrailContentScript()}).
     *
     * <p>Output: {@code {run, toolCalls, blocked, decisions, _tool_call_overrides,
     * _blocked_calls}}: the calls that run, one reason for each tool whose calls were blocked, one
     * entry for each call of the turn ({@code {ref, tool, outcome, group, by}}: {@code ran}, {@code
     * fixed} or {@code blocked}, and for a fix or a block the index of the group and {@code
     * readVerdicts}' guardrails behind it; the server names them, see {@link
     * org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent#DECISIONS}),
     * the arguments of each call that a guardrail changed (see {@link #TOOL_CALL_OVERRIDES}), and
     * the message for each blocked call (see {@link #BLOCKED_CALLS}). Both maps are by call
     * reference. The message does not repeat the arguments, which can hold the content a guardrail
     * rejected.
     *
     * <p>A group counts only when the model calls its tool in this turn. The guardrails of a tool
     * run only in such a turn, so the results of a group whose tool is not called are from an
     * earlier turn. A group decides only about the calls of its own tool (rules T1, T3 and T8 of
     * specs/agent-guardrails/tool-guardrails.md). For each called tool:
     *
     * <ul>
     *   <li>{@code retry}, or any failed verdict that is not a {@code fix}, a human approval or a
     *       human edit, blocks the calls of the tool: they do not run. A human reject or {@code
     *       raise} ended the run before this script.
     *   <li>When a {@code fix} or a human edit changed the content, the call runs with the
     *       arguments of the {@code Arguments:} line of the content after the last guardrail (see
     *       {@link #formatToolCallsScript()}). The calls are blocked when the tool has more than
     *       one call in the turn, when that content has not exactly one {@code Arguments:} line
     *       with a JSON object, or when its {@code Tool:} line names another tool.
     * </ul>
     */
    public static String resolveToolCallsScript() {
        return iife(
                TO_PLAIN
                        + READ_VERDICTS
                        + "  var calls = toPlain($.toolCalls) || [];"
                        + "  var groups = toPlain($.groups) || [];"
                        + "  var blockedTools = {};"
                        + "  var blockedCalls = {};"
                        + "  var reasons = [];"
                        + "  var changedCalls = {};"
                        + "  var outcomes = {};"
                        + "  function parseFix(tool, toolCalls, text) {"
                        + "    if (toolCalls.length !== 1 || typeof text !== 'string') return null;"
                        + "    var tools = [], args = [];"
                        + "    var lines = text.split('\\n');"
                        + "    for (var l = 0; l < lines.length; l++) {"
                        + "      var t = /^\\s*Tool\\s*:\\s*(.*?)\\s*$/.exec(lines[l]);"
                        + "      if (t) tools.push(t[1]);"
                        + "      var a = /^\\s*Arguments\\s*:\\s*(.*)$/.exec(lines[l]);"
                        + "      if (a) args.push(a[1]);"
                        + "    }"
                        + "    if (args.length !== 1 || tools.length > 1) return null;"
                        + "    if (tools.length === 1 && tools[0] !== tool) return null;"
                        + "    var parsed;"
                        + "    try { parsed = JSON.parse(args[0]); } catch (e) { return null; }"
                        + "    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) return null;"
                        + "    return parsed;"
                        + "  }"
                        + "  function applyArgs(call, parsed) {"
                        + "    var old = call.inputParameters || call.input || {};"
                        + "    if (old.method !== undefined) parsed.method = old.method;"
                        + "    if (call.inputParameters === undefined && call.input !== undefined) call.input = parsed;"
                        + "    else call.inputParameters = parsed;"
                        + "  }"
                        + "  for (var gi = 0; gi < groups.length; gi++) {"
                        + "    var group = groups[gi] || {};"
                        + "    var toolCalls = [];"
                        + "    for (var c = 0; c < calls.length; c++) {"
                        + "      if (calls[c] && calls[c].name === group.tool) toolCalls.push(calls[c]);"
                        + "    }"
                        + "    if (toolCalls.length === 0) continue;"
                        + "    var verdicts = readVerdicts(group);"
                        + "    if (verdicts.blocked.length === 0 && group.changed === true) {"
                        + "      var parsed = parseFix(group.tool, toolCalls, group.content);"
                        + "      if (parsed === null) {"
                        + "        for (var fr = 0; fr < verdicts.fixers.length; fr++) {"
                        + "          verdicts.blocked.push(verdicts.fixers[fr]);"
                        + "          verdicts.blockedBy.push(verdicts.fixedBy[fr]);"
                        + "        }"
                        + "        if (verdicts.blocked.length === 0) verdicts.blocked.push('the fixed call could not be applied');"
                        + "      } else {"
                        + "        applyArgs(toolCalls[0], parsed);"
                        + "        changedCalls[String(toolCalls[0].taskReferenceName || toolCalls[0].name)] = toolCalls[0].inputParameters || toolCalls[0].input;"
                        + "        outcomes[group.tool] = {outcome: 'fixed', group: gi, by: verdicts.fixedBy};"
                        + "      }"
                        + "    }"
                        + "    if (verdicts.blocked.length > 0) {"
                        + "      blockedTools[group.tool] = verdicts.blocked;"
                        + "      reasons.push(group.tool + ' (' + verdicts.blocked.join('; ') + ')');"
                        + "      outcomes[group.tool] = {outcome: 'blocked', group: gi, by: verdicts.blockedBy};"
                        + "    }"
                        + "  }"
                        + "  var decisions = [];"
                        + "  for (var d = 0; d < calls.length; d++) {"
                        + "    if (!calls[d]) continue;"
                        + "    var o = outcomes[calls[d].name];"
                        + "    var entry = {ref: String(calls[d].taskReferenceName || calls[d].name),"
                        + "                 tool: String(calls[d].name), outcome: o ? o.outcome : 'ran'};"
                        + "    if (o) { entry.group = o.group; entry.by = o.by; }"
                        + "    decisions.push(entry);"
                        + "  }"
                        + "  var run = [];"
                        + "  for (var r = 0; r < calls.length; r++) {"
                        + "    if (!calls[r]) continue;"
                        + "    var why = blockedTools[calls[r].name];"
                        + "    if (!why) { run.push(calls[r]); continue; }"
                        + "    var parts = [];"
                        + "    for (var w = 0; w < why.length; w++) parts.push(String(why[w]).replace(/[\\s.]+$/, ''));"
                        + "    var message = '[A guardrail blocked this call, so it did not run: ' + parts.join('; ')"
                        + "      + '. Call the tool again with arguments that comply, or answer without it.]';"
                        + "    blockedCalls[String(calls[r].taskReferenceName || calls[r].name)] = message;"
                        + "  }"
                        + "  var out = {run: run.length > 0, toolCalls: run, blocked: reasons, decisions: decisions};"
                        + "  out['"
                        + TOOL_CALL_OVERRIDES
                        + "'] = changedCalls;"
                        + "  out['"
                        + BLOCKED_CALLS
                        + "'] = blockedCalls;"
                        + "  return out;");
    }

    /**
     * Format the results of one tool for its result guardrails.
     *
     * <p>Input: {@code $.joinOutput} (the JOIN output of the turn), {@code $.toolCalls} (the calls
     * that ran) and {@code $.tool}. Output: {@code {formatted, count}}. With one result, {@code
     * formatted} is the text of the result itself, so a {@code fix} can replace it directly. With
     * more results, it is one {@code Tool:} / {@code Result:} block for each result.
     */
    public static String formatToolResultsScript() {
        return iife(
                TO_PLAIN
                        + TOOL_RESULTS_JS
                        + "  var jo = toPlain($.joinOutput) || {};"
                        + "  var calls = toPlain($.toolCalls) || [];"
                        + "  var keys = keysOfTool(jo, calls, $.tool);"
                        + "  var texts = [], blocks = [];"
                        + "  for (var i = 0; i < keys.length; i++) {"
                        + "    var text = resultText(jo[keys[i]]);"
                        + "    texts.push(text);"
                        + "    blocks.push('Tool: ' + $.tool + '\\nResult: ' + text + '\\n---');"
                        + "  }"
                        + "  return {formatted: texts.length === 1 ? texts[0] : blocks.join('\\n'),"
                        + "          count: texts.length};");
    }

    /**
     * Apply the result guardrails of a turn to the JOIN output.
     *
     * <p>Input: {@code $.joinOutput}, {@code $.toolCalls} (the calls that ran) and {@code
     * $.groups}, one group for each tool with result guardrails: {@code {tool, guards, humans,
     * content, changed}} (see {@link #resolveToolCallsScript()}). A group counts only when its tool
     * ran in this turn. For each such tool:
     *
     * <ul>
     *   <li>When a {@code fix} or a human edit changed the content, the content after the last
     *       guardrail replaces the result. The results are blocked when the tool has more than one
     *       result in the turn.
     *   <li>{@code retry}, or any failed verdict that is not a {@code fix}, a human approval or a
     *       human edit, replaces each result of the tool with a blocked message. The tool does not
     *       run again.
     *   <li>A human approval keeps the result. {@code raise} and a human reject ended the run
     *       before this script; the tool already ran.
     * </ul>
     *
     * <p>A replaced result keeps its {@code _state_updates}. Results of other tools do not change.
     * Output: {@code {joinOutput, decisions, _tool_result_overrides}}: the JOIN output with the
     * replacements, one entry for each result of a tool with result guardrails ({@code {ref, tool,
     * outcome, group, by}}: {@code kept}, {@code fixed} or {@code blocked}, as in {@link
     * #resolveToolCallsScript()}), then one entry {@code no_result} for each call of such a tool
     * that ran with no result in the JOIN output (it failed, or it returned nothing; CCOR-13881),
     * and a map from tool task reference name to its replacement text, for the history mapper (see
     * {@link #TOOL_RESULT_OVERRIDES}).
     */
    public static String applyToolResultsScript() {
        return iife(
                TO_PLAIN
                        + READ_VERDICTS
                        + TOOL_RESULTS_JS
                        + "  var jo = toPlain($.joinOutput) || {};"
                        + "  var calls = toPlain($.toolCalls) || [];"
                        + "  var groups = toPlain($.groups) || [];"
                        + "  var overrides = {};"
                        + "  var decisions = [], noResults = [];"
                        + "  function callsWithoutResult(tool) {"
                        + "    var refs = [];"
                        + "    for (var c = 0; c < calls.length; c++) {"
                        + "      if (!calls[c] || calls[c].name !== tool) continue;"
                        + "      var ref = String(calls[c].taskReferenceName || calls[c].name);"
                        + "      var found = false;"
                        + "      for (var k in jo) { if (k === ref || k.indexOf(ref + '_') === 0) { found = true; break; } }"
                        + "      if (!found) refs.push(ref);"
                        + "    }"
                        + "    return refs;"
                        + "  }"
                        + "  function decide(keys, tool, outcome, gi, by) {"
                        + "    for (var j = 0; j < keys.length; j++)"
                        + "      decisions.push({ref: keys[j], tool: tool, outcome: outcome, group: gi, by: by});"
                        + "  }"
                        + "  function replace(k, text) {"
                        + "    var entry = jo[k];"
                        + "    if (entry && typeof entry === 'object' && entry._agent_tool_output !== undefined) {"
                        + "      var inner = entry._agent_tool_output;"
                        + "      var wrapped = {result: text};"
                        + "      if (inner && typeof inner === 'object' && inner._state_updates !== undefined)"
                        + "        wrapped._state_updates = inner._state_updates;"
                        + "      entry._agent_tool_output = wrapped;"
                        + "    } else {"
                        + "      var replaced = {result: text};"
                        + "      if (entry && typeof entry === 'object') {"
                        + "        if (entry._state_updates !== undefined) replaced._state_updates = entry._state_updates;"
                        + "        if (entry._agent_tool_name !== undefined) replaced._agent_tool_name = entry._agent_tool_name;"
                        + "      }"
                        + "      jo[k] = replaced;"
                        + "    }"
                        + "    overrides[k] = text;"
                        + "  }"
                        + "  for (var gi = 0; gi < groups.length; gi++) {"
                        + "    var group = groups[gi] || {};"
                        + "    var keys = keysOfTool(jo, calls, group.tool);"
                        + "    var missing = callsWithoutResult(group.tool);"
                        + "    for (var m = 0; m < missing.length; m++)"
                        + "      noResults.push({ref: missing[m], tool: group.tool, outcome: 'no_result', group: gi, by: []});"
                        + "    if (keys.length === 0) continue;"
                        + "    var verdicts = readVerdicts(group);"
                        + "    if (verdicts.blocked.length === 0 && group.changed === true) {"
                        + "      if (keys.length === 1 && group.content !== null && group.content !== undefined) {"
                        + "        replace(keys[0], String(group.content));"
                        + "        decide(keys, group.tool, 'fixed', gi, verdicts.fixedBy);"
                        + "        continue;"
                        + "      }"
                        + "      for (var fr = 0; fr < verdicts.fixers.length; fr++) {"
                        + "        verdicts.blocked.push(verdicts.fixers[fr]);"
                        + "        verdicts.blockedBy.push(verdicts.fixedBy[fr]);"
                        + "      }"
                        + "      if (verdicts.blocked.length === 0) verdicts.blocked.push('the fixed result could not be applied');"
                        + "    }"
                        + "    if (verdicts.blocked.length > 0) {"
                        + "      var message = '[The result of ' + group.tool"
                        + "        + ' was blocked by a guardrail: ' + verdicts.blocked.join('; ') + ']';"
                        + "      for (var j = 0; j < keys.length; j++) replace(keys[j], message);"
                        + "      decide(keys, group.tool, 'blocked', gi, verdicts.blockedBy);"
                        + "    } else {"
                        + "      decide(keys, group.tool, 'kept', gi, []);"
                        + "    }"
                        + "  }"
                        + "  var out = {joinOutput: jo, decisions: decisions.concat(noResults)};"
                        + "  out['"
                        + TOOL_RESULT_OVERRIDES
                        + "'] = overrides;"
                        + "  return out;");
    }

    /**
     * Normalize a framework/custom guardrail worker result into Conductor-Agents' internal
     * guardrail contract.
     *
     * <p>An output without a verdict fails closed with {@code on_fail: raise}: an empty output, an
     * output that is not an object, an object without {@code passed}, a non-null {@code on_fail} or
     * the tripwire fields, a {@code passed} that is not {@code true} or {@code false}, or a
     * tripwire output ({@code output_info}) whose {@code tripwire_triggered} is missing or is not
     * {@code true} or {@code false} (decision D10 of specs/agent-guardrails/tool-guardrails.md). A
     * retry would get the same answer.
     */
    public static String customGuardrailNormalizeScript() {
        return iife(
                "  var raw = $.worker_output;"
                        + "  var guardrailName = $.guardrail_name || 'guardrail';"
                        + "  var defaultOnFail = $.default_on_fail || 'retry';"
                        // A tool-call turn is legally empty, so an output guardrail must treat it
                        // as a pass. toolCalls is only bound for output guardrails; tool-level
                        // guardrails leave it unset and fall through to normal evaluation.
                        + "  var __toolCalls = $.toolCalls;"
                        + "  if (__toolCalls && __toolCalls.length > 0) {"
                        + "    return {passed: true, message: '', on_fail: null,"
                        + "            fixed_output: null, guardrail_name: guardrailName,"
                        + "            should_continue: false};"
                        + "  }"
                        + "  var iteration = $.iteration || 0;"
                        + "  var max_retries = $.max_retries || 0;"
                        + "  function escalate(of, fixedOutput) {"
                        + "    if (of === 'retry' && iteration >= max_retries) return 'raise';"
                        + "    if (of === 'fix' && (fixedOutput === null || fixedOutput === undefined)) return 'raise';"
                        + "    return of;"
                        + "  }"
                        + "  function didPass(raw, onFail) {"
                        + "    if (raw.passed !== undefined) return raw.passed === true;"
                        + "    return onFail === 'pass';"
                        + "  }"
                        + "  function noVerdict(why) {"
                        + "    return {passed: false,"
                        + "            message: guardrailName + ' returned no verdict: '"
                        + "                + (why || 'its output has no passed or on_fail field'),"
                        + "            on_fail: 'raise', fixed_output: null, guardrail_name: guardrailName,"
                        + "            should_continue: false};"
                        + "  }"
                        + "  if (raw == null) return noVerdict();"
                        + "  if (typeof raw === 'object' && raw.result !== undefined"
                        + "      && raw.on_fail === undefined && raw.onFail === undefined"
                        + "      && raw.tripwire_triggered === undefined && raw.tripwireTriggered === undefined"
                        + "      && raw.output_info === undefined && raw.outputInfo === undefined) {"
                        + "    raw = raw.result;"
                        + "  }"
                        + "  if (raw != null && typeof raw === 'object'"
                        + "      && (raw.on_fail !== undefined || raw.onFail !== undefined"
                        + "          || raw.passed !== undefined || raw.fixed_output !== undefined"
                        + "          || raw.fixedOutput !== undefined)) {"
                        + "    var existingOnFail = raw.on_fail !== undefined ? raw.on_fail : raw.onFail;"
                        + "    var fixedOutput = raw.fixed_output !== undefined ? raw.fixed_output : raw.fixedOutput;"
                        + "    if (raw.passed === undefined && existingOnFail == null) return noVerdict();"
                        + "    if (raw.passed !== undefined && typeof raw.passed !== 'boolean') {"
                        + "      return noVerdict('its passed field is not true or false');"
                        + "    }"
                        + "    var passed = didPass(raw, existingOnFail);"
                        + "    var actualOnFail = passed ? (existingOnFail === 'pass' ? 'pass' : null) : escalate(existingOnFail || defaultOnFail, fixedOutput);"
                        + "    return {passed: passed, message: raw.message || '', on_fail: actualOnFail,"
                        + "            fixed_output: fixedOutput, guardrail_name: raw.guardrail_name || raw.guardrailName || guardrailName,"
                        + "            should_continue: actualOnFail === 'retry'};"
                        + "  }"
                        + "  if (raw != null && typeof raw === 'object'"
                        + "      && (raw.tripwire_triggered !== undefined || raw.tripwireTriggered !== undefined"
                        + "          || raw.output_info !== undefined || raw.outputInfo !== undefined)) {"
                        + "    var tripwires = [raw.tripwire_triggered, raw.tripwireTriggered]"
                        + "        .filter(function(t) { return t !== undefined; });"
                        + "    if (tripwires.length === 0) return noVerdict('its output has no tripwire_triggered field');"
                        + "    for (var ti = 0; ti < tripwires.length; ti++) {"
                        + "      if (typeof tripwires[ti] !== 'boolean') {"
                        + "        return noVerdict('its tripwire_triggered field is not true or false');"
                        + "      }"
                        + "    }"
                        // Either spelling set to true triggers the tripwire: when the two
                        // disagree, the content does not get through.
                        + "    var tripwire = tripwires.indexOf(true) >= 0;"
                        + "    var info = raw.output_info !== undefined ? raw.output_info : raw.outputInfo;"
                        + "    var reason = '';"
                        + "    if (typeof info === 'string') {"
                        + "      reason = info;"
                        + "    } else if (info != null && typeof info === 'object' && info.reason != null) {"
                        + "      reason = String(info.reason);"
                        + "    }"
                        + "    if (!tripwire) {"
                        + "      return {passed: true, message: reason, on_fail: null,"
                        + "              fixed_output: null, guardrail_name: guardrailName,"
                        + "              should_continue: false};"
                        + "    }"
                        + "    var tripwireOnFail = escalate(defaultOnFail, null);"
                        + "    return {passed: false, message: reason || (guardrailName + ' triggered'),"
                        + "            on_fail: tripwireOnFail, fixed_output: null,"
                        + "            guardrail_name: guardrailName, should_continue: tripwireOnFail === 'retry'};"
                        + "  }"
                        + "  return noVerdict();");
    }

    /** Normalize a framework callable's instruction result to a plain string. */
    public static String normalizeInstructionsScript() {
        return iife(
                "  var raw = $.worker_output;"
                        + "  if (raw == null) return '';"
                        + "  if (typeof raw === 'string') return raw;"
                        + "  if (typeof raw === 'number' || typeof raw === 'boolean') return String(raw);"
                        + "  if (typeof raw === 'object' && raw.result !== undefined) {"
                        + "    if (raw.result == null) return '';"
                        + "    if (typeof raw.result === 'string') return raw.result;"
                        + "    if (typeof raw.result === 'number' || typeof raw.result === 'boolean') return String(raw.result);"
                        + "    return JSON.stringify(raw.result);"
                        + "  }"
                        + "  return JSON.stringify(raw);");
    }

    /**
     * Build the output resolution JavaScript. Checks if a guardrail fix or human edit stored a
     * replacement output in workflow variables, and uses it instead of the raw LLM output.
     *
     * <p>A fix or an edit replaces the output only when it corrected the answer of the last turn:
     * {@code $.fixed_turn} and {@code $.edited_turn} (the task id of the LLM call whose answer was
     * corrected) must equal {@code $.turn} (the task id of the last LLM call). A correction of an
     * earlier turn does not replace a later answer that passed the guardrails.
     */
    public static String resolveOutputScript() {
        return iife(
                "  var fixed = $.fixed_output;"
                        + "  var edited = $.edited_output;"
                        + "  var turn = $.turn;"
                        + "  function ofLastTurn(t) { return t != null && t !== '' && t === turn; }"
                        + "  if (edited != null && edited !== '' && edited !== 'null'"
                        + "      && ofLastTurn($.edited_turn)) {"
                        + "    return {result: edited, finishReason: 'STOP'};"
                        + "  } else if (fixed != null && fixed !== '' && fixed !== 'null'"
                        + "      && ofLastTurn($.fixed_turn)) {"
                        + "    return {result: fixed, finishReason: 'STOP'};"
                        + "  } else {"
                        + "    return {result: $.llm_result, finishReason: $.finish_reason};"
                        + "  }");
    }

    /**
     * Build the tool call enrichment JavaScript. Injects {@code _agent_state} from {@code
     * $.agentState} into worker (SIMPLE) tasks so that ToolContext.state is available server-side.
     * Injects {@code _allowed_commands} for CLI (SIMPLE) tasks so that per-agent command whitelists
     * are enforced even when multiple agents share the same worker.
     */
    public static String enrichToolsScript(
            String httpConfigJson,
            String mcpConfigJson,
            String mediaConfigJson,
            String agentToolConfigJson,
            String ragConfigJson,
            String cliConfigJson,
            String humanConfigJson,
            String wmqConfigJson,
            String decisionConfigJson,
            String knownToolNamesJson) {
        return iife(
                "  var httpCfg = "
                        + httpConfigJson
                        + ";"
                        + "  var mcpCfg = "
                        + mcpConfigJson
                        + ";"
                        + "  var mediaCfg = "
                        + mediaConfigJson
                        + ";"
                        + "  var agentToolCfg = "
                        + agentToolConfigJson
                        + ";"
                        + "  var ragCfg = "
                        + ragConfigJson
                        + ";"
                        + "  var cliCfg = "
                        + cliConfigJson
                        + ";"
                        + "  var humanCfg = "
                        + humanConfigJson
                        + ";"
                        + "  var wmqCfg = "
                        + wmqConfigJson
                        + ";"
                        + "  var decisionCfg = "
                        + decisionConfigJson
                        + ";"
                        + "  var knownNames = "
                        + knownToolNamesJson
                        + ";"
                        // Convert inert #{NAME} credential markers to ${workflow.secrets.NAME}
                        // references
                        // at dynamic-task emission. The '$' + '{...' split is load-bearing: the
                        // contiguous
                        // secret-reference literal must never appear in this script's SOURCE (the
                        // INLINE
                        // task's input), or conductor's substituteSecrets would resolve it to
                        // plaintext at
                        // the INLINE's hand-off and the plaintext would persist via the script's
                        // output.
                        + "  var _sec = function(h) { var o = {}; h = h || {};"
                        + "    for (var _hk in h) { o[_hk] = String(h[_hk]).replace(/#\\{([A-Za-z_][A-Za-z0-9_.]*)\\}/g,"
                        + "      function(_m, _n) { return '$' + '{workflow.secrets.' + _n + '}'; }); }"
                        + "    return o; };"
                        + "  var _plain = function(v) { var o = {}; if (v == null) return o;"
                        + "    if (typeof v.entrySet === 'function') { var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = e.getValue(); } return o; }"
                        + "    for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) o[k] = v[k]; } return o; };"
                        + "  var agentState = $.agentState || {};"
                        + "  var tcs = $.toolCalls || [];"
                        + "  var result = [];"
                        + "  for (var i = 0; i < tcs.length; i++) {"
                        + "    var tc = tcs[i]; var n = tc.name;"
                        // Validate the tool name. If the LLM hallucinates a name we
                        // didn't expose, replace the SIMPLE task with an INLINE task
                        // that returns an error to the conversation. Without this the
                        // SIMPLE task gets queued under the unknown name with no worker
                        // polling for it and the workflow hangs forever.
                        + "    var isCfg = !!(httpCfg[n] || mcpCfg[n] || agentToolCfg[n] ||"
                        + "                  mediaCfg[n] || ragCfg[n] || humanCfg[n] || wmqCfg[n] || decisionCfg[n]);"
                        // Reject any name not in the agent's declared tools. The
                        // previous gate (``hasKnownNames``) skipped this check when
                        // ``knownNames`` was empty, which allowed an agent declared
                        // with ``tools=[]`` and only ``prefill_tools`` to dispatch
                        // hallucinated calls to the prefill workers (registered for
                        // prefill execution but never advertised to the LLM). With
                        // this tighter check, an empty knownNames means NO tool is
                        // callable by the LLM — exactly the prefill-only contract.
                        + "    var isUnknown = !isCfg && !(knownNames && knownNames[n]);"
                        + "    if (isUnknown) {"
                        + "      var availList = [];"
                        + "      for (var nm in knownNames) availList.push(nm);"
                        + "      var unknownErr = ('Unknown tool \\'' + n + '\\'. Available tools: ' + availList.join(', '));"
                        + "      var errTask = {name: n, taskReferenceName: tc.taskReferenceName || n,"
                        + "                     type: 'INLINE',"
                        + "                     inputParameters: {evaluatorType: 'graaljs',"
                        + "                       expression: 'function e(){return {result: $.errorMessage, is_error: true};} e();',"
                        + "                       errorMessage: unknownErr},"
                        + "                     optional: true};"
                        + "      result.push(errTask);"
                        + "      continue;"
                        + "    }"
                        // A model may call the same tool more than once in a turn. Dynamic fork
                        // references must be unique or JOIN silently aliases results.
                        + "    var t = {name: n, taskReferenceName: (tc.taskReferenceName || n) + '_' + i,"
                        + "             type: tc.type || 'SIMPLE', inputParameters: tc.inputParameters || {},"
                        + "             optional: true,"
                        + "             retryCount: 2, retryLogic: 'LINEAR_BACKOFF',"
                        + "             retryDelaySeconds: 2};"
                        + "    if (httpCfg[n]) {"
                        + "      t.type = 'HTTP';"
                        + "      var hc = httpCfg[n];"
                        + "      var hargs = _plain(tc.inputParameters);"
                        + "      var huri = hc.url || '';"
                        + "      var hmethod = String(hc.method || 'GET').toUpperCase();"
                        + "      var bodyless = hmethod === 'GET' || hmethod === 'HEAD' || hmethod === 'DELETE' || hmethod === 'OPTIONS';"
                        + "      var hbody = {}; for (var ha in hargs) { if (ha !== 'method') hbody[ha] = hargs[ha]; }"
                        // Optional URI templating: pathTemplate consumes {param}s from
                        // the LLM's arguments (URL-encoded); queryParams append the
                        // listed args as a query string. Consumed args leave the body.
                        // Tools without these keys keep the static-uri/args-as-body
                        // shape unchanged.
                        + "      if (hc.pathTemplate || hc.queryParams || bodyless) {"
                        + "        var consumed = {method:true};"
                        + "        if (hc.pathTemplate) {"
                        + "          huri = huri + hc.pathTemplate.replace(/\\{(\\w+)\\}/g,"
                        + "            function(m, k) { consumed[k] = true;"
                        + "              return encodeURIComponent(String(hargs[k] == null ? '' : hargs[k])); });"
                        + "        }"
                        + "        var queryKeys = hc.queryParams || (bodyless ? Object.keys(hargs) : []);"
                        + "        if (queryKeys.length) {"
                        + "          var qs = [];"
                        + "          for (var qi = 0; qi < queryKeys.length; qi++) {"
                        + "            var qk = queryKeys[qi]; var qv = hargs[qk];"
                        + "            if (qk === 'method' || qv == null || qv === '') continue; consumed[qk] = true;"
                        + "            if (Array.isArray(qv)) { for (var qj = 0; qj < qv.length; qj++) { if (qv[qj] != null && qv[qj] !== '') qs.push(encodeURIComponent(qk) + '=' + encodeURIComponent(String(qv[qj]))); } }"
                        + "            else { var qtext = typeof qv === 'object' ? JSON.stringify(qv) : String(qv); if (qtext != null) qs.push(encodeURIComponent(qk) + '=' + encodeURIComponent(qtext)); }"
                        + "          }"
                        + "          if (qs.length) { var hash = huri.indexOf('#'); var base = hash >= 0 ? huri.substring(0, hash) : huri; var frag = hash >= 0 ? huri.substring(hash) : ''; huri = base + (base.indexOf('?') >= 0 && !base.endsWith('?') ? '&' : '?') + qs.join('&') + frag; }"
                        + "        }"
                        + "        hbody = {};"
                        + "        if (!bodyless) { for (var hk in hargs) { if (!consumed[hk]) hbody[hk] = hargs[hk]; } }"
                        + "      }"
                        + "      var hrequest = {"
                        + "        uri: huri,"
                        + "        method: hmethod,"
                        + "        headers: _sec(hc.headers),"
                        + "        accept: hc.accept || 'application/json',"
                        + "        contentType: hc.contentType || 'application/json',"
                        + "        connectionTimeOut: 30000,"
                        + "        readTimeOut: 30000};"
                        + "      if (!bodyless) hrequest.body = hbody;"
                        + "      t.inputParameters = {http_request: hrequest};"
                        + "    } else if (mcpCfg[n]) {"
                        + "      t.type = 'CALL_MCP_TOOL';"
                        + "      t.name = 'call_mcp_tool';"
                        + "      t.inputParameters = {"
                        + "        mcpServer: mcpCfg[n].mcpServer || '',"
                        + "        method: n,"
                        + "        arguments: Object.keys(_plain(tc.inputParameters)).filter(function(k) { return k !== 'method'; }).reduce(function(a, k) { a[k] = _plain(tc.inputParameters)[k]; return a; }, {}),"
                        + "        headers: _sec(mcpCfg[n].headers)};"
                        + workflowToolDispatchBranch()
                        + "    } else if (agentToolCfg[n]) {"
                        + "      t.type = 'SUB_WORKFLOW';"
                        + "      t.name = agentToolCfg[n].workflowName;"
                        + "      t.subWorkflowParam = {name: agentToolCfg[n].workflowName, version: 1};"
                        + "      var _p = tc.inputParameters || {};"
                        + "      var _req = _p.request || _p.prompt || _p.message || _p.input || _p.query || '';"
                        + "      if (!_req && typeof _p === 'object') {"
                        + "        for (var _k in _p) {"
                        + "          if (_k !== 'method' && typeof _p[_k] === 'string' && _p[_k].length > 0) { _req = _p[_k]; break; }"
                        + "        }"
                        + "      }"
                        + "      if (!_req || _req === '{}' || _req === JSON.stringify(_p)) {"
                        + "        _req = $.userPrompt || '';"
                        + "      }"
                        + "      if (!_req) _req = JSON.stringify(_p);"
                        + "      t.inputParameters = {"
                        + "        prompt: _req,"
                        + "        session_id: $.session_id || '',"
                        // Current UTC date, evaluated when this dispatch script runs —
                        // sub-agent prompts reference ${workflow.input.__today__} to
                        // anchor relative-date queries without drifting from a date
                        // computed at compile/boot time.
                        + "        __today__: new Date().toISOString().slice(0, 10)};"
                        + "      if (agentToolCfg[n].retryCount !== undefined) t.retryCount = agentToolCfg[n].retryCount;"
                        + "      if (agentToolCfg[n].retryDelaySeconds !== undefined) t.retryDelaySeconds = agentToolCfg[n].retryDelaySeconds;"
                        + "      if (agentToolCfg[n].optional !== undefined) t.optional = agentToolCfg[n].optional;"
                        + "    } else if (mediaCfg[n]) {"
                        + "      t.type = mediaCfg[n].taskType;"
                        + "      t.name = mediaCfg[n].taskType.toLowerCase();"
                        + "      var merged = {};"
                        + "      var defs = mediaCfg[n].defaults || {};"
                        + "      for (var k in defs) { merged[k] = defs[k]; }"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { merged[k] = inp[k]; }"
                        + "      t.inputParameters = merged;"
                        + "    } else if (ragCfg[n]) {"
                        + "      t.type = ragCfg[n].taskType;"
                        + "      t.name = ragCfg[n].taskType.toLowerCase();"
                        + "      var merged = {};"
                        + "      var defs = ragCfg[n].defaults || {};"
                        + "      for (var k in defs) { merged[k] = defs[k]; }"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { merged[k] = inp[k]; }"
                        + "      t.inputParameters = merged;"
                        + "    } else if (humanCfg[n]) {"
                        + "      t.type = 'HUMAN';"
                        + "      t.name = n;"
                        + "      var hDef = {assignmentCompletionStrategy: 'LEAVE_OPEN',"
                        + "                  displayName: humanCfg[n].displayName || n,"
                        + "                  userFormTemplate: {version: 0}};"
                        + "      var hInputs = {__humanTaskDefinition: hDef};"
                        + "      hInputs.response_schema = {type: 'object', properties: {"
                        + "        response: {type: 'string', title: 'Response',"
                        + "                   description: 'Provide your response'}}};"
                        + "      hInputs.response_ui_schema = {'ui:order': ['response'],"
                        + "        response: {'ui:widget': 'textarea'}};"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { hInputs[k] = inp[k]; }"
                        + "      if (humanCfg[n].description) hInputs._description = humanCfg[n].description;"
                        + "      t.inputParameters = hInputs;"
                        + "      t.optional = false;"
                        + "    } else if (wmqCfg[n]) {"
                        + "      t.type = 'PULL_WORKFLOW_MESSAGES';"
                        + "      t.name = n;"
                        + "      t.inputParameters = {batchSize: wmqCfg[n].batchSize || 1};"
                        + "      t.retryCount = 0;"
                        + "      t.optional = false;"
                        + decisionToolDispatchScript()
                        + "    if (t.type === 'SIMPLE') {"
                        + "      t.inputParameters._agent_state = agentState;"
                        + "      if (cliCfg[n]) { t.inputParameters._allowed_commands = cliCfg[n].allowedCommands; }"
                        + "    }"
                        + "    t.inputParameters._agent_tool_name = n;"
                        + "    result.push(t);"
                        + "  }"
                        + "  return {dynamicTasks: result};");
    }

    /** Build tool filter inline script. */
    public static String filterToolsScript(String allSpecsJson) {
        return iife(
                "  var allTools = "
                        + allSpecsJson
                        + ";"
                        + "  var raw = $.selectedNames || '[]';"
                        + "  var selected;"
                        + "  try { selected = typeof raw === 'string' ? JSON.parse(raw) : raw; }"
                        + "  catch(e) { selected = []; }"
                        + "  if (!Array.isArray(selected)) {"
                        + "    if (selected && selected.selected_tools) selected = selected.selected_tools;"
                        + "    else selected = [];"
                        + "  }"
                        + "  var nameSet = {};"
                        + "  for (var i = 0; i < selected.length; i++) nameSet[selected[i]] = true;"
                        + "  var result = [];"
                        + "  for (var i = 0; i < allTools.length; i++) {"
                        + "    if (nameSet[allTools[i].name]) result.push(allTools[i]);"
                        + "  }"
                        + "  if (result.length === 0) result = allTools;"
                        + "  return {tools: result};");
    }

    /** Build round-robin select script (simple: iteration % N). */
    public static String roundRobinSelectScript(int numAgents) {
        return "(function() { return String($.iteration % " + numAgents + "); })()";
    }

    /** Build random select script (simple: random * N). */
    public static String randomSelectScript(int numAgents) {
        return "(function() { return String(Math.floor(Math.random() * " + numAgents + ")); })()";
    }

    /** Build constrained round-robin select script with allowed transitions. */
    public static String constrainedRoundRobinScript(String idxMapJson, int numAgents) {
        return iife(
                "  var allowed = "
                        + idxMapJson
                        + ";"
                        + "  var last = String($.last_agent);"
                        + "  var candidates = allowed[last];"
                        + "  if (!candidates) candidates = Array.from(Array("
                        + numAgents
                        + ").keys());"
                        + "  var idx = $.iteration % candidates.length;"
                        + "  return String(candidates[idx]);");
    }

    /** Build constrained random select script with allowed transitions. */
    public static String constrainedRandomScript(String idxMapJson, int numAgents) {
        return iife(
                "  var allowed = "
                        + idxMapJson
                        + ";"
                        + "  var last = String($.last_agent);"
                        + "  var candidates = allowed[last];"
                        + "  if (!candidates) candidates = Array.from(Array("
                        + numAgents
                        + ").keys());"
                        + "  var pick = candidates[Math.floor(Math.random() * candidates.length)];"
                        + "  return String(pick);");
    }

    /** Build concat script for multi-agent transcript accumulation. */
    public static String concatScript(String agentName) {
        return "(function() { var r = $.response; "
                + "r = (r == null || r === undefined) ? '' : (typeof r === 'object' ? JSON.stringify(r) : String(r)); "
                + "return $.prev + '\\n\\n["
                + agentName
                + "]: ' + r; })()";
    }

    /**
     * Swarm-aware concat script. Unlike {@link #concatScript}, a turn that ended on tool calls
     * (result {@code []}/{@code {}}/empty) contributes nothing instead of polluting the transcript
     * with {@code [agent]: []}, and a handoff is annotated as {@code [agent -> target]: <transfer
     * message>} so the receiving agent sees the delegation intent, not just the routing.
     *
     * <p>Input: {@code prev} → conversation so far, {@code response} → agent result, {@code
     * is_transfer}/{@code transfer_to}/{@code transfer_message} → the agent sub-workflow's transfer
     * outputs. Output: the updated conversation string.
     */
    public static String swarmConcatScript(String agentName) {
        return "(function() { var r = $.response; "
                + "r = (r == null || r === undefined) ? '' : (typeof r === 'object' ? JSON.stringify(r) : String(r)); "
                + "if (r === '[]' || r === '{}') r = ''; "
                + "var out = $.prev; "
                + "if (r !== '') out = out + '\\n\\n["
                + agentName
                + "]: ' + r; "
                + "var isT = ($.is_transfer === true || $.is_transfer === 'true'); "
                + "var t = ($.transfer_to == null) ? '' : String($.transfer_to); "
                + "if (isT && t !== '') { "
                + "var m = ($.transfer_message == null) ? '' : String($.transfer_message); "
                + "out = out + '\\n\\n["
                + agentName
                + " -> ' + t + ']' + (m !== '' ? ': ' + m : ''); } "
                + "return out; })()";
    }

    /**
     * Normalize a coordinator/router decision to a canonical agent name or {@code DONE}.
     *
     * <p>Routers (LLM or user worker) are prompted to answer with a single agent name or DONE, but
     * real outputs arrive wrapped ({@code **backend_dev**}, quoted, trailing period), in the wrong
     * case, embedded in prose ("route to backend_dev"), or hallucinated (an agent that doesn't
     * exist). Before this normalizer, any unrecognized output silently fell into the SWITCH default
     * case and ran the FIRST agent while the conversation annotation recorded the bogus name — fuel
     * for infinite delegation loops.
     *
     * <p>Algorithm (deterministic, no LLM): coerce to string; strip wrapping non-word characters
     * from both ends; case-insensitive exact match against agent names → canonical name;
     * case-insensitive {@code done} → {@code DONE}; otherwise a word-boundary substring scan,
     * longest name first with matched spans blanked (so a name that is a substring of another —
     * {@code dev} vs {@code backend_dev} — can't double-match); exactly one distinct agent matched
     * → that agent; anything else → {@code DONE} (terminating gracefully beats ghost work).
     * Matching uses manual boundary checks, never a regex built from agent names (metacharacter
     * injection).
     *
     * <p>MUST return a plain string: Conductor INLINE output lands under {@code output.result}, and
     * the DO_WHILE term condition compares {@code $.<norm>['result'] != 'DONE'}. A map-shaped
     * return would make that comparison always true and recreate the infinite loop. The raw router
     * output remains visible as this task's {@code raw} input in the execution UI.
     *
     * <p>Input: {@code raw} → the router task's {@code output.result}. Output: canonical agent name
     * or {@code DONE}.
     */
    public static String normalizeRouterDecisionScript(List<String> agentNames) {
        return iife(
                "var agents = "
                        + toJson(agentNames)
                        + ";"
                        + "var raw = $.raw;"
                        + "if (raw == null) return 'DONE';"
                        + "var s = String(raw).trim();"
                        + "var isWord = function(c) {"
                        + "  return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')"
                        + "      || (c >= '0' && c <= '9') || c === '_';"
                        + "};"
                        // Strip wrapping non-word chars from BOTH ends (markdown, quotes, punct).
                        + "var start = 0, end = s.length;"
                        + "while (start < end && !isWord(s.charAt(start))) start++;"
                        + "while (end > start && !isWord(s.charAt(end - 1))) end--;"
                        + "s = s.substring(start, end);"
                        + "if (s === '') return 'DONE';"
                        + "var lower = s.toLowerCase();"
                        // Exact match first — also lets an agent named 'done_checker' route
                        // before the DONE check below.
                        + "for (var i = 0; i < agents.length; i++) {"
                        + "  if (lower === String(agents[i]).toLowerCase()) return agents[i];"
                        + "}"
                        + "if (lower === 'done') return 'DONE';"
                        // Word-boundary substring scan, longest name first; blank matched spans
                        // so shorter names can't re-match inside a longer match.
                        + "var sorted = agents.slice().sort(function(a, b) {"
                        + "  return String(b).length - String(a).length;"
                        + "});"
                        + "var scan = lower;"
                        + "var matched = [];"
                        + "for (var j = 0; j < sorted.length; j++) {"
                        + "  var name = String(sorted[j]);"
                        + "  var nl = name.toLowerCase();"
                        + "  var from = 0; var found = false;"
                        + "  while (true) {"
                        + "    var idx = scan.indexOf(nl, from);"
                        + "    if (idx < 0) break;"
                        + "    var beforeOk = idx === 0 || !isWord(scan.charAt(idx - 1));"
                        + "    var afterIdx = idx + nl.length;"
                        + "    var afterOk = afterIdx >= scan.length || !isWord(scan.charAt(afterIdx));"
                        + "    if (beforeOk && afterOk) {"
                        + "      found = true;"
                        + "      scan = scan.substring(0, idx)"
                        + "          + Array(nl.length + 1).join('#') + scan.substring(afterIdx);"
                        + "      from = afterIdx;"
                        + "    } else {"
                        + "      from = idx + 1;"
                        + "    }"
                        + "  }"
                        + "  if (found) matched.push(name);"
                        + "}"
                        + "if (matched.length === 1) return matched[0];"
                        + "return 'DONE';");
    }

    /**
     * Extract the {@code message} argument from the first {@code _transfer_to_} tool call in an
     * LLM's {@code toolCalls} output. Mirrors the SDK check_transfer worker's first-wins selection
     * so the extracted message always belongs to the transfer that actually happens.
     *
     * <p>Input: {@code tool_calls} → {@code <llm>.output.toolCalls}. Output: the transfer message
     * string, or {@code ''} when there is no transfer call or it carries no message.
     */
    public static String extractTransferMessageScript() {
        return extractTransferMessageScript(null);
    }

    /**
     * Extract a transfer message only for an exact compiler-generated transfer name.
     *
     * <p>The allow-list is important: user tools are allowed to contain the transfer-looking
     * substring in their name, and those ordinary tools must never annotate or route a swarm
     * handoff merely because of their spelling.
     */
    public static String extractTransferMessageScript(Map<String, String> allowedTools) {
        String allowedCheck =
                allowedTools == null
                        ? "name.indexOf('_transfer_to_') < 0"
                        : "allowed[name] === undefined";
        // Java interop: tool call entries are Java Maps — use .get(k) with property fallback,
        // matching flatMergeContextScript.
        return iife(
                "var allowed="
                        + toJson(allowedTools == null ? Map.of() : allowedTools)
                        + ";var calls = $.tool_calls;"
                        + "if (calls == null) return '';"
                        + "for (var i = 0; i < calls.length; i++) {"
                        + "  var c = calls[i]; if (c == null) continue;"
                        + "  var name = (c.get ? c.get('name') : c.name);"
                        + "  name = (name == null) ? '' : String(name);"
                        + "  if ("
                        + allowedCheck
                        + ") continue;"
                        + "  var params = (c.get ? c.get('inputParameters') : c.inputParameters);"
                        + "  if (params == null) return '';"
                        + "  var m = (params.get ? params.get('message') : params.message);"
                        + "  return (m == null) ? '' : String(m);"
                        + "}"
                        + "return '';");
    }

    /**
     * Return the first valid generated SWARM transfer call. The allow-list is compiled from the
     * source agent's permitted transitions, so a hallucinated or disallowed transfer is never a
     * routing signal. The map shape is intentionally compiler-local; no agent-definition wire
     * contract is involved.
     */
    public static String detectTransferScript(Map<String, String> allowedTools) {
        return iife(
                "var allowed="
                        + toJson(allowedTools)
                        + ";var calls=$.tool_calls||[];"
                        + "for(var i=0;i<calls.length;i++){var c=calls[i]||{};"
                        + "var n=c.get?c.get('name'):c.name; n=n==null?'':String(n);"
                        + "if(allowed[n]===undefined) continue;"
                        + "var p=c.get?c.get('inputParameters'):c.inputParameters;"
                        + "var m=p==null?'':(p.get?p.get('message'):p.message);"
                        + "return {is_transfer:true,transfer_to:allowed[n],transfer_message:m==null?'':String(m)};}"
                        + "return {is_transfer:false,transfer_to:'',transfer_message:''};");
    }

    /** Build human task validation script for guardrails. */
    public static String humanValidateScript() {
        return iife(
                "  var raw = $.human_output;"
                        + "  if (!raw) return {needs_normalize: true, raw_text: ''};"
                        + "  var raw_text;"
                        + "  if (typeof raw === 'string') { raw_text = raw; }"
                        + "  else if (typeof raw.result === 'string') { raw_text = raw.result; }"
                        + "  else { var p = []; for (var k in raw) { p.push(k + ': ' + raw[k]); }"
                        + "         raw_text = p.join(', '); }"
                        + "  if (typeof raw === 'object' && typeof raw.approved === 'boolean') {"
                        + "    return {"
                        + "      needs_normalize: false,"
                        + "      approved: raw.approved,"
                        + "      edited_output: raw.edited_output || null,"
                        + "      reason: raw.reason || null,"
                        + "      raw_text: raw_text"
                        + "    };"
                        + "  }"
                        + "  if (typeof raw === 'object' && typeof raw.approved === 'string') {"
                        + "    var a = raw.approved.toLowerCase().trim();"
                        + "    if (a === 'true' || a === 'yes' || a === 'y') {"
                        + "      return {needs_normalize: false, approved: true,"
                        + "              edited_output: raw.edited_output || null, reason: raw.reason || null,"
                        + "              raw_text: raw_text};"
                        + "    }"
                        + "    if (a === 'false' || a === 'no' || a === 'n') {"
                        + "      return {needs_normalize: false, approved: false,"
                        + "              edited_output: null, reason: raw.reason || null,"
                        + "              raw_text: raw_text};"
                        + "    }"
                        + "  }"
                        + "  return {needs_normalize: true, raw_text: raw_text};");
    }

    /** Build human process script for guardrail decision merging. */
    public static String humanProcessScript() {
        return iife(
                "  var validated = $.validated;"
                        + "  var normalized = $.normalized;"
                        + "  var data = (validated && !validated.needs_normalize) ? validated : (normalized || {});"
                        + "  if (data.approved) {"
                        + "    return {action: 'approve', result: $.llm_output};"
                        + "  } else if (data.edited_output) {"
                        + "    return {action: 'edit', result: data.edited_output};"
                        + "  } else {"
                        + "    var reason = data.reason || 'Rejected by human reviewer';"
                        + "    return {action: 'reject', reason: reason};"
                        + "  }");
    }

    /**
     * Build approval validate script for tool approval flow. Like humanValidateScript but without
     * edited_output field.
     */
    public static String approvalValidateScript() {
        return iife(
                "  var raw = $.human_output;"
                        + "  if (!raw) return {needs_normalize: true, raw_text: '', extra: {}};"
                        + "  var raw_text;"
                        + "  if (typeof raw === 'string') { raw_text = raw; }"
                        + "  else if (typeof raw.result === 'string') { raw_text = raw.result; }"
                        + "  else { var p = []; for (var k in raw) { p.push(k + ': ' + raw[k]); }"
                        + "         raw_text = p.join(', '); }"
                        +
                        // Collect extra fields (everything except approved/reason)
                        "  var extra = {};"
                        + "  if (typeof raw === 'object') {"
                        + "    for (var k in raw) {"
                        + "      if (k !== 'approved' && k !== 'reason') { extra[k] = raw[k]; }"
                        + "    }"
                        + "  }"
                        + "  if (typeof raw === 'object' && typeof raw.approved === 'boolean') {"
                        + "    return {needs_normalize: false, approved: raw.approved,"
                        + "            reason: raw.reason || null, raw_text: raw_text, extra: extra};"
                        + "  }"
                        + "  if (typeof raw === 'object' && typeof raw.approved === 'string') {"
                        + "    var a = raw.approved.toLowerCase().trim();"
                        + "    if (a === 'true' || a === 'yes' || a === 'y') {"
                        + "      return {needs_normalize: false, approved: true, reason: raw.reason || null,"
                        + "              raw_text: raw_text, extra: extra};"
                        + "    }"
                        + "    if (a === 'false' || a === 'no' || a === 'n') {"
                        + "      return {needs_normalize: false, approved: false, reason: raw.reason || null,"
                        + "              raw_text: raw_text, extra: extra};"
                        + "    }"
                        + "  }"
                        + "  return {needs_normalize: true, raw_text: raw_text, extra: extra};");
    }

    /**
     * Build the MCP prepare/merge script that combines static tool specs with dynamically
     * discovered MCP tools from LIST_MCP_TOOLS tasks.
     *
     * <p>At runtime this script:
     *
     * <ol>
     *   <li>Parses static (non-MCP) tool specs from a baked-in JSON literal
     *   <li>Reads discovered tools from each LIST_MCP_TOOLS task output
     *   <li>Converts each discovered tool into a tool spec with {@code type: "CALL_MCP_TOOL"}
     *   <li>Builds an {@code mcpConfig} map (tool name → server URL + headers)
     *   <li>Checks whether total tool count exceeds the threshold
     * </ol>
     *
     * @param staticSpecsJson JSON array of static tool specs (baked in at compile time)
     * @param serverCount number of MCP servers (each provides $.discovered_N input)
     * @param serversJson JSON array of [{serverUrl, headers}, ...] for each server
     * @param maxTools threshold for filtering
     */
    public static String mcpPrepareScript(
            String staticSpecsJson, int serverCount, String serversJson, int maxTools) {
        StringBuilder discoveredReads = new StringBuilder();
        for (int i = 0; i < serverCount; i++) {
            discoveredReads
                    .append("  var d")
                    .append(i)
                    .append(" = $.discovered_")
                    .append(i)
                    .append(" || [];");
        }
        StringBuilder mergeLoop = new StringBuilder();
        for (int i = 0; i < serverCount; i++) {
            mergeLoop.append(
                    "  for (var i = 0; i < d"
                            + i
                            + ".length; i++) {"
                            + "    var t = d"
                            + i
                            + "[i];"
                            + "    var s = servers["
                            + i
                            + "];"
                            + "    specs.push({name: t.name, type: 'CALL_MCP_TOOL',"
                            + "      description: t.description || '',"
                            + "      inputSchema: _json(t.inputSchema || {type:'object',properties:{}}),"
                            // OrkesLLM resolves unmarked tools by name against integrations and
                            // task
                            // definitions, which can replace (or drop) the schema returned by the
                            // MCP
                            // server. Discovery results are already complete tool definitions.
                            + "      selfDescribing: true,"
                            + "      configParams: {mcpServer: s.serverUrl, headers: s.headers || {}, selfDescribing: true}});"
                            + "    mcpCfg[t.name] = {mcpServer: s.serverUrl, headers: s.headers || {}};"
                            + "  }");
        }

        return iife(
                "  var specs = "
                        + staticSpecsJson
                        + ";"
                        + "  var servers = "
                        + serversJson
                        + ";"
                        + "  var mcpCfg = {};"
                        // INLINE receives task output as Java Map/List host objects. Returning one
                        // directly makes Graal serialize it as {}, silently stripping nested JSON
                        // Schema fields before LLM_CHAT_COMPLETE receives the tool spec.
                        + "  var _json = function(v) {"
                        + "    if (v == null || typeof v !== 'object') return v;"
                        + "    if (Array.isArray(v)) { var a = []; for (var ai = 0; ai < v.length; ai++) a.push(_json(v[ai])); return a; }"
                        + "    if (typeof v.entrySet === 'function') { var o = {}; var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = _json(e.getValue()); } return o; }"
                        + "    if (typeof v.iterator === 'function') { var l = []; var li = v.iterator();"
                        + "      while (li.hasNext()) l.push(_json(li.next())); return l; }"
                        + "    var p = {}; for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) p[k] = _json(v[k]); } return p;"
                        + "  };"
                        + discoveredReads
                        + mergeLoop
                        + "  return {tools: specs, mcpConfig: mcpCfg,"
                        + "    needsFilter: specs.length > "
                        + maxTools
                        + "};");
    }

    /**
     * Build the API prepare/merge script that combines static tool specs with dynamically
     * discovered API tools from LIST_API_TOOLS tasks, alongside any existing MCP discovery.
     *
     * <p>At runtime this script:
     *
     * <ol>
     *   <li>Parses static (non-API) tool specs from a baked-in JSON literal
     *   <li>Reads discovered tools from each LIST_API_TOOLS task output
     *   <li>Converts each discovered tool into a tool spec with {@code type: "HTTP"}
     *   <li>Builds an {@code apiConfig} map (tool name &rarr; baseUrl + method + path + headers)
     *   <li>Merges with MCP config from any parallel MCP discovery
     *   <li>Checks whether total tool count exceeds the threshold
     * </ol>
     *
     * @param staticSpecsJson JSON array of static tool specs (baked in at compile time)
     * @param mcpServerCount number of MCP servers (each provides $.mcp_discovered_N input)
     * @param mcpServersJson JSON array of [{serverUrl, headers}, ...] for each MCP server
     * @param apiServerCount number of API sources (each provides $.api_discovered_N input)
     * @param apiServersJson JSON array of [{headers}, ...] for each API source
     * @param maxTools threshold for filtering
     */
    public static String apiPrepareScript(
            String staticSpecsJson,
            int mcpServerCount,
            String mcpServersJson,
            int apiServerCount,
            String apiServersJson,
            int maxTools) {
        // ── MCP discovered reads ──
        StringBuilder mcpDiscoveredReads = new StringBuilder();
        for (int i = 0; i < mcpServerCount; i++) {
            mcpDiscoveredReads
                    .append("  var md")
                    .append(i)
                    .append(" = $.mcp_discovered_")
                    .append(i)
                    .append(" || [];");
        }
        StringBuilder mcpMergeLoop = new StringBuilder();
        for (int i = 0; i < mcpServerCount; i++) {
            mcpMergeLoop.append(
                    "  for (var i = 0; i < md"
                            + i
                            + ".length; i++) {"
                            + "    var t = md"
                            + i
                            + "[i];"
                            + "    var s = mcpServers["
                            + i
                            + "];"
                            + "    specs.push({name: t.name, type: 'CALL_MCP_TOOL',"
                            + "      description: t.description || '',"
                            + "      inputSchema: _json(t.inputSchema || {type:'object',properties:{}}),"
                            // Keep the dynamic MCP path equivalent to static Conductor-Agents tool
                            // specs.
                            + "      selfDescribing: true,"
                            + "      configParams: {mcpServer: s.serverUrl, headers: s.headers || {}, selfDescribing: true}});"
                            + "    mcpCfg[t.name] = {mcpServer: s.serverUrl, headers: s.headers || {}};"
                            + "  }");
        }

        // ── API discovered reads ──
        StringBuilder apiDiscoveredReads = new StringBuilder();
        for (int i = 0; i < apiServerCount; i++) {
            apiDiscoveredReads
                    .append("  var ad")
                    .append(i)
                    .append(" = $.api_discovered_")
                    .append(i)
                    .append(" || {};");
        }
        StringBuilder apiMergeLoop = new StringBuilder();
        for (int i = 0; i < apiServerCount; i++) {
            apiMergeLoop.append(
                    "  var apiTools"
                            + i
                            + " = ad"
                            + i
                            + ".tools || [];"
                            + "  var apiBase"
                            + i
                            + " = ad"
                            + i
                            + ".baseUrl || '';"
                            + "  var apiSrv"
                            + i
                            + " = apiServers["
                            + i
                            + "];"
                            + "  for (var i = 0; i < apiTools"
                            + i
                            + ".length; i++) {"
                            + "    var at = apiTools"
                            + i
                            + "[i];"
                            + "    specs.push({name: at.name, type: 'HTTP',"
                            + "      description: at.description || '',"
                            // API discovery has the same complete-schema contract as MCP discovery.
                            + "      inputSchema: _json(at.inputSchema || {type:'object',properties:{}}),"
                            + "      selfDescribing: true, configParams: {selfDescribing: true}});"
                            + "    apiCfg[at.name] = {baseUrl: apiBase"
                            + i
                            + ","
                            + "      method: at.method || 'GET', path: at.path || '',"
                            + "      headers: apiSrv"
                            + i
                            + ".headers || {}};"
                            + "  }");
        }

        return iife(
                "  var specs = "
                        + staticSpecsJson
                        + ";"
                        + "  var mcpServers = "
                        + mcpServersJson
                        + ";"
                        + "  var apiServers = "
                        + apiServersJson
                        + ";"
                        + "  var mcpCfg = {};"
                        + "  var apiCfg = {};"
                        // Materialize Java-backed discovery output before it becomes an INLINE
                        // result; nested JSON Schema maps otherwise serialize as {}.
                        + "  var _json = function(v) {"
                        + "    if (v == null || typeof v !== 'object') return v;"
                        + "    if (Array.isArray(v)) { var a = []; for (var ai = 0; ai < v.length; ai++) a.push(_json(v[ai])); return a; }"
                        + "    if (typeof v.entrySet === 'function') { var o = {}; var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = _json(e.getValue()); } return o; }"
                        + "    if (typeof v.iterator === 'function') { var l = []; var li = v.iterator();"
                        + "      while (li.hasNext()) l.push(_json(li.next())); return l; }"
                        + "    var p = {}; for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) p[k] = _json(v[k]); } return p;"
                        + "  };"
                        + mcpDiscoveredReads
                        + mcpMergeLoop
                        + apiDiscoveredReads
                        + apiMergeLoop
                        + "  return {tools: specs, mcpConfig: mcpCfg, apiConfig: apiCfg,"
                        + "    needsFilter: specs.length > "
                        + maxTools
                        + "};");
    }

    /**
     * Build tool enrichment script with dynamic MCP config from runtime input.
     *
     * <p>Like {@link #enrichToolsScript} but reads {@code mcpCfg} from {@code $.mcpConfig} (runtime
     * input from the prepare task) instead of a baked-in JSON literal. HTTP and media configs are
     * still baked in since they're known at compile time.
     */
    public static String enrichToolsScriptDynamic(
            String httpConfigJson,
            String mediaConfigJson,
            String agentToolConfigJson,
            String ragConfigJson,
            String humanConfigJson,
            String wmqConfigJson,
            String decisionConfigJson,
            String knownToolNamesJson) {
        return iife(
                "  var httpCfg = "
                        + httpConfigJson
                        + ";"
                        + "  var mcpCfg = $.mcpConfig || {};"
                        + "  var apiCfg = $.apiConfig || {};"
                        + "  var mediaCfg = "
                        + mediaConfigJson
                        + ";"
                        + "  var agentToolCfg = "
                        + agentToolConfigJson
                        + ";"
                        + "  var ragCfg = "
                        + ragConfigJson
                        + ";"
                        + "  var humanCfg = "
                        + humanConfigJson
                        + ";"
                        + "  var wmqCfg = "
                        + wmqConfigJson
                        + ";"
                        + "  var decisionCfg = "
                        + decisionConfigJson
                        + ";"
                        + "  var knownNames = "
                        + knownToolNamesJson
                        + ";"
                        // See enrichToolsScript: markers -> secret refs at emission; the '$' +
                        // '{...'
                        // split keeps the contiguous reference literal out of the script source.
                        + "  var _sec = function(h) { var o = {}; h = h || {};"
                        + "    for (var _hk in h) { o[_hk] = String(h[_hk]).replace(/#\\{([A-Za-z_][A-Za-z0-9_.]*)\\}/g,"
                        + "      function(_m, _n) { return '$' + '{workflow.secrets.' + _n + '}'; }); }"
                        + "    return o; };"
                        + "  var _plain = function(v) { var o = {}; if (v == null) return o;"
                        + "    if (typeof v.entrySet === 'function') { var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = e.getValue(); } return o; }"
                        + "    for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) o[k] = v[k]; } return o; };"
                        + "  var agentState = $.agentState || {};"
                        + "  var tcs = $.toolCalls || [];"
                        + "  var result = [];"
                        + "  for (var i = 0; i < tcs.length; i++) {"
                        + "    var tc = tcs[i]; var n = tc.name;"
                        // Reject hallucinated tool names (see enrichToolsScript above
                        // for context). Without this the SIMPLE task gets queued under
                        // an unknown name and the workflow hangs forever.
                        + "    var isCfg = !!(httpCfg[n] || mcpCfg[n] || apiCfg[n] || agentToolCfg[n] ||"
                        + "                  mediaCfg[n] || ragCfg[n] || humanCfg[n] || wmqCfg[n] || decisionCfg[n]);"
                        // See ``enrichToolsScript`` above — empty knownNames means
                        // NO tool is callable by the LLM (locks down the prefill-only
                        // leak path).
                        + "    var isUnknown = !isCfg && !(knownNames && knownNames[n]);"
                        + "    if (isUnknown) {"
                        + "      var availList = [];"
                        + "      for (var nm in knownNames) availList.push(nm);"
                        + "      var unknownErr = ('Unknown tool \\'' + n + '\\'. Available tools: ' + availList.join(', '));"
                        + "      var errTask = {name: n, taskReferenceName: tc.taskReferenceName || n,"
                        + "                     type: 'INLINE',"
                        + "                     inputParameters: {evaluatorType: 'graaljs',"
                        + "                       expression: 'function e(){return {result: $.errorMessage, is_error: true};} e();',"
                        + "                       errorMessage: unknownErr},"
                        + "                     optional: true};"
                        + "      result.push(errTask);"
                        + "      continue;"
                        + "    }"
                        + "    var t = {name: n, taskReferenceName: tc.taskReferenceName || n,"
                        + "             type: tc.type || 'SIMPLE', inputParameters: tc.inputParameters || {},"
                        + "             optional: true,"
                        + "             retryCount: 2, retryLogic: 'LINEAR_BACKOFF',"
                        + "             retryDelaySeconds: 2};"
                        + "    if (httpCfg[n]) {"
                        + "      t.type = 'HTTP';"
                        + "      var hc = httpCfg[n];"
                        + "      var hargs = _plain(tc.inputParameters);"
                        + "      var huri = hc.url || '';"
                        + "      var hmethod = String(hc.method || 'GET').toUpperCase();"
                        + "      var bodyless = hmethod === 'GET' || hmethod === 'HEAD' || hmethod === 'DELETE' || hmethod === 'OPTIONS';"
                        + "      var hbody = {}; for (var ha in hargs) { if (ha !== 'method') hbody[ha] = hargs[ha]; }"
                        // Optional URI templating: pathTemplate consumes {param}s from
                        // the LLM's arguments (URL-encoded); queryParams append the
                        // listed args as a query string. Consumed args leave the body.
                        // Tools without these keys keep the static-uri/args-as-body
                        // shape unchanged.
                        + "      if (hc.pathTemplate || hc.queryParams || bodyless) {"
                        + "        var consumed = {method:true};"
                        + "        if (hc.pathTemplate) {"
                        + "          huri = huri + hc.pathTemplate.replace(/\\{(\\w+)\\}/g,"
                        + "            function(m, k) { consumed[k] = true;"
                        + "              return encodeURIComponent(String(hargs[k] == null ? '' : hargs[k])); });"
                        + "        }"
                        + "        var queryKeys = hc.queryParams || (bodyless ? Object.keys(hargs) : []);"
                        + "        if (queryKeys.length) {"
                        + "          var qs = [];"
                        + "          for (var qi = 0; qi < queryKeys.length; qi++) {"
                        + "            var qk = queryKeys[qi]; var qv = hargs[qk];"
                        + "            if (qk === 'method' || qv == null || qv === '') continue; consumed[qk] = true;"
                        + "            if (Array.isArray(qv)) { for (var qj = 0; qj < qv.length; qj++) { if (qv[qj] != null && qv[qj] !== '') qs.push(encodeURIComponent(qk) + '=' + encodeURIComponent(String(qv[qj]))); } }"
                        + "            else { var qtext = typeof qv === 'object' ? JSON.stringify(qv) : String(qv); if (qtext != null) qs.push(encodeURIComponent(qk) + '=' + encodeURIComponent(qtext)); }"
                        + "          }"
                        + "          if (qs.length) { var hash = huri.indexOf('#'); var base = hash >= 0 ? huri.substring(0, hash) : huri; var frag = hash >= 0 ? huri.substring(hash) : ''; huri = base + (base.indexOf('?') >= 0 && !base.endsWith('?') ? '&' : '?') + qs.join('&') + frag; }"
                        + "        }"
                        + "        hbody = {};"
                        + "        if (!bodyless) { for (var hk in hargs) { if (!consumed[hk]) hbody[hk] = hargs[hk]; } }"
                        + "      }"
                        + "      var hrequest = {"
                        + "        uri: huri,"
                        + "        method: hmethod,"
                        + "        headers: _sec(hc.headers),"
                        + "        accept: hc.accept || 'application/json',"
                        + "        contentType: hc.contentType || 'application/json',"
                        + "        connectionTimeOut: 30000,"
                        + "        readTimeOut: 30000};"
                        + "      if (!bodyless) hrequest.body = hbody;"
                        + "      t.inputParameters = {http_request: hrequest};"
                        + "    } else if (mcpCfg[n]) {"
                        + "      t.type = 'CALL_MCP_TOOL';"
                        + "      t.name = 'call_mcp_tool';"
                        + "      t.inputParameters = {"
                        + "        mcpServer: mcpCfg[n].mcpServer || '',"
                        + "        method: n,"
                        + "        arguments: Object.keys(_plain(tc.inputParameters)).filter(function(k) { return k !== 'method'; }).reduce(function(a, k) { a[k] = _plain(tc.inputParameters)[k]; return a; }, {}),"
                        + "        headers: _sec(mcpCfg[n].headers)};"
                        + "    } else if (apiCfg[n]) {"
                        + "      var api = apiCfg[n];"
                        + "      var uri = api.baseUrl + api.path;"
                        + "      var params = {};"
                        + "      var inp = _plain(tc.inputParameters);"
                        + "      for (var k in inp) { if (k !== 'method') params[k] = inp[k]; }"
                        + "      var pathParams = (uri.match(/\\{(\\w+)\\}/g) || []);"
                        + "      for (var j = 0; j < pathParams.length; j++) {"
                        + "        var key = pathParams[j].replace(/[{}]/g, '');"
                        + "        if (params[key] !== undefined) {"
                        + "          uri = uri.replace(pathParams[j], encodeURIComponent(String(params[key])));"
                        + "          delete params[key];"
                        + "        }"
                        + "      }"
                        + "      var method = api.method.toUpperCase();"
                        + "      if (method === 'GET' || method === 'DELETE' || method === 'HEAD' || method === 'OPTIONS') {"
                        + "        var qs = Object.keys(params).filter(function(k) { return params[k] != null && params[k] !== ''; }).map(function(k) {"
                        + "          return encodeURIComponent(k) + '=' + encodeURIComponent(typeof params[k] === 'object' ? JSON.stringify(params[k]) : String(params[k]));"
                        + "        }).join('&');"
                        + "        if (qs) { var hash = uri.indexOf('#'); var base = hash >= 0 ? uri.substring(0, hash) : uri; var frag = hash >= 0 ? uri.substring(hash) : ''; uri = base + (base.indexOf('?') >= 0 && !base.endsWith('?') ? '&' : '?') + qs + frag; }"
                        + "        t.type = 'HTTP';"
                        + "        t.inputParameters = {http_request: {uri: uri, method: method,"
                        + "          headers: _sec(api.headers), accept: 'application/json',"
                        + "          contentType: 'application/json',"
                        + "          connectionTimeOut: 30000, readTimeOut: 30000}};"
                        + "      } else {"
                        + "        t.type = 'HTTP';"
                        + "        t.inputParameters = {http_request: {uri: uri, method: method,"
                        + "          headers: _sec(api.headers), body: params,"
                        + "          accept: 'application/json', contentType: 'application/json',"
                        + "          connectionTimeOut: 30000, readTimeOut: 30000}};"
                        + "      }"
                        + workflowToolDispatchBranch()
                        + "    } else if (agentToolCfg[n]) {"
                        + "      t.type = 'SUB_WORKFLOW';"
                        + "      t.name = agentToolCfg[n].workflowName;"
                        + "      t.subWorkflowParam = {name: agentToolCfg[n].workflowName, version: 1};"
                        + "      var _p = tc.inputParameters || {};"
                        + "      var _req = _p.request || _p.prompt || _p.message || _p.input || _p.query || '';"
                        + "      if (!_req && typeof _p === 'object') {"
                        + "        for (var _k in _p) {"
                        + "          if (_k !== 'method' && typeof _p[_k] === 'string' && _p[_k].length > 0) { _req = _p[_k]; break; }"
                        + "        }"
                        + "      }"
                        + "      if (!_req || _req === '{}' || _req === JSON.stringify(_p)) {"
                        + "        _req = $.userPrompt || '';"
                        + "      }"
                        + "      if (!_req) _req = JSON.stringify(_p);"
                        + "      t.inputParameters = {"
                        + "        prompt: _req,"
                        + "        session_id: $.session_id || '',"
                        // Current UTC date, evaluated when this dispatch script runs —
                        // sub-agent prompts reference ${workflow.input.__today__} to
                        // anchor relative-date queries without drifting from a date
                        // computed at compile/boot time.
                        + "        __today__: new Date().toISOString().slice(0, 10)};"
                        + "      if (agentToolCfg[n].retryCount !== undefined) t.retryCount = agentToolCfg[n].retryCount;"
                        + "      if (agentToolCfg[n].retryDelaySeconds !== undefined) t.retryDelaySeconds = agentToolCfg[n].retryDelaySeconds;"
                        + "      if (agentToolCfg[n].optional !== undefined) t.optional = agentToolCfg[n].optional;"
                        + "    } else if (mediaCfg[n]) {"
                        + "      t.type = mediaCfg[n].taskType;"
                        + "      t.name = mediaCfg[n].taskType.toLowerCase();"
                        + "      var merged = {};"
                        + "      var defs = mediaCfg[n].defaults || {};"
                        + "      for (var k in defs) { merged[k] = defs[k]; }"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { merged[k] = inp[k]; }"
                        + "      t.inputParameters = merged;"
                        + "    } else if (ragCfg[n]) {"
                        + "      t.type = ragCfg[n].taskType;"
                        + "      t.name = ragCfg[n].taskType.toLowerCase();"
                        + "      var merged = {};"
                        + "      var defs = ragCfg[n].defaults || {};"
                        + "      for (var k in defs) { merged[k] = defs[k]; }"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { merged[k] = inp[k]; }"
                        + "      t.inputParameters = merged;"
                        + "    } else if (humanCfg[n]) {"
                        + "      t.type = 'HUMAN';"
                        + "      t.name = n;"
                        + "      var hDef = {assignmentCompletionStrategy: 'LEAVE_OPEN',"
                        + "                  displayName: humanCfg[n].displayName || n,"
                        + "                  userFormTemplate: {version: 0}};"
                        + "      var hInputs = {__humanTaskDefinition: hDef};"
                        + "      hInputs.response_schema = {type: 'object', properties: {"
                        + "        response: {type: 'string', title: 'Response',"
                        + "                   description: 'Provide your response'}}};"
                        + "      hInputs.response_ui_schema = {'ui:order': ['response'],"
                        + "        response: {'ui:widget': 'textarea'}};"
                        + "      var inp = tc.inputParameters || {};"
                        + "      for (var k in inp) { hInputs[k] = inp[k]; }"
                        + "      if (humanCfg[n].description) hInputs._description = humanCfg[n].description;"
                        + "      t.inputParameters = hInputs;"
                        + "      t.optional = false;"
                        + "    } else if (wmqCfg[n]) {"
                        + "      t.type = 'PULL_WORKFLOW_MESSAGES';"
                        + "      t.name = n;"
                        + "      t.inputParameters = {batchSize: wmqCfg[n].batchSize || 1};"
                        + "      t.retryCount = 0;"
                        + "      t.optional = false;"
                        + decisionToolDispatchScript()
                        + "    if (t.type === 'SIMPLE') {"
                        + "      t.inputParameters._agent_state = agentState;"
                        + "    }"
                        + "    result.push(t);"
                        + "  }"
                        + "  return {dynamicTasks: result};");
    }

    /**
     * Emits a dynamic branchless SWITCH task for a decision tool call. Both static and
     * runtime-discovered tool paths execute the same generated task contract.
     */
    private static String decisionToolDispatchScript() {
        return "    } else if (decisionCfg[n]) {"
                + "      var dc = decisionCfg[n]; var dargs = _plain(tc.inputParameters);"
                + "      t.type = 'SWITCH'; t.name = 'SWITCH'; t.evaluatorType = 'decision';"
                + "      t.expression = dc.question || '';"
                + "      t.decisionCases = {}; t.defaultCase = [];"
                + "      t.inputParameters = {model: dc.model, questions: dc.questions,"
                + "        state: dargs.state != null ? dargs.state : (dargs.input != null ? dargs.input : $.userPrompt)};"
                + "      if (dc.provider != null) t.inputParameters.provider = dc.provider;"
                + "    }";
    }

    /**
     * Build tool filter script that reads the tool list from a runtime input instead of a baked-in
     * JSON literal.
     */
    public static String filterToolsScriptDynamic() {
        return iife(
                "  var allTools = $.allTools || [];"
                        + "  var _json = function(v) {"
                        + "    if (v == null || typeof v !== 'object') return v;"
                        + "    if (Array.isArray(v)) { var a = []; for (var ai = 0; ai < v.length; ai++) a.push(_json(v[ai])); return a; }"
                        + "    if (typeof v.entrySet === 'function') { var o = {}; var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = _json(e.getValue()); } return o; }"
                        + "    if (typeof v.iterator === 'function') { var l = []; var li = v.iterator();"
                        + "      while (li.hasNext()) l.push(_json(li.next())); return l; }"
                        + "    var p = {}; for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) p[k] = _json(v[k]); } return p;"
                        + "  };"
                        + "  var raw = $.selectedNames || '[]';"
                        + "  var selected;"
                        + "  try { selected = typeof raw === 'string' ? JSON.parse(raw) : raw; }"
                        + "  catch(e) { selected = []; }"
                        + "  if (!Array.isArray(selected)) {"
                        + "    if (selected && selected.selected_tools) selected = selected.selected_tools;"
                        + "    else selected = [];"
                        + "  }"
                        + "  var nameSet = {};"
                        + "  for (var i = 0; i < selected.length; i++) nameSet[selected[i]] = true;"
                        + "  var result = [];"
                        + "  for (var i = 0; i < allTools.length; i++) {"
                        + "    if (nameSet[allTools[i].name]) result.push(_json(allTools[i]));"
                        + "  }"
                        + "  if (result.length === 0) result = _json(allTools);"
                        + "  return {tools: result};");
    }

    /**
     * Build the MCP resolve script that picks the final tools and mcpConfig from either the filter
     * output or the prepare output, depending on which path was taken in the threshold SWITCH.
     */
    public static String mcpResolveScript() {
        return iife(
                "  var filtered = $.filtered_tools;"
                        + "  var prepared = $.prepared_tools;"
                        + "  var mcpConfig = $.mcpConfig;"
                        + "  var apiConfig = $.apiConfig;"
                        + "  var _json = function(v) {"
                        + "    if (v == null || typeof v !== 'object') return v;"
                        + "    if (Array.isArray(v)) { var a = []; for (var ai = 0; ai < v.length; ai++) a.push(_json(v[ai])); return a; }"
                        + "    if (typeof v.entrySet === 'function') { var o = {}; var it = v.entrySet().iterator();"
                        + "      while (it.hasNext()) { var e = it.next(); o[String(e.getKey())] = _json(e.getValue()); } return o; }"
                        + "    if (typeof v.iterator === 'function') { var l = []; var li = v.iterator();"
                        + "      while (li.hasNext()) l.push(_json(li.next())); return l; }"
                        + "    var p = {}; for (var k in v) { if (Object.prototype.hasOwnProperty.call(v, k)) p[k] = _json(v[k]); } return p;"
                        + "  };"
                        + "  var tools = (filtered && filtered.length > 0) ? filtered : prepared;"
                        + "  return {tools: _json(tools), mcpConfig: _json(mcpConfig), apiConfig: _json(apiConfig)};");
    }

    /**
     * Build the catalog text inline script for dynamic tool filtering. Builds the LLM prompt
     * catalog from the runtime tools list.
     */
    public static String filterCatalogScript(int maxTools) {
        return iife(
                "  var tools = $.tools || [];"
                        + "  var lines = [];"
                        + "  for (var i = 0; i < tools.length; i++) {"
                        + "    lines.push('- ' + tools[i].name + ': ' + (tools[i].description || ''));"
                        + "  }"
                        + "  return {catalog: lines.join('\\n'), maxTools: "
                        + maxTools
                        + "};");
    }

    /**
     * Format custom data from a human approval response into a readable system message for the LLM.
     * Returns an empty string if no extra data.
     */
    public static String formatHumanFeedbackScript() {
        return iife(
                "  var extra = $.extra || {};"
                        + "  var reason = $.reason || '';"
                        + "  var parts = [];"
                        + "  for (var k in extra) { parts.push(k + ': ' + JSON.stringify(extra[k])); }"
                        + "  if (parts.length === 0 && !reason) return '';"
                        + "  var msg = 'Human reviewer feedback:';"
                        + "  if (reason) msg += ' Reason: ' + reason + '.';"
                        + "  if (parts.length > 0) msg += ' Additional context: ' + parts.join(', ') + '.';"
                        + "  return msg;");
    }

    /**
     * Validate human output for graph-node HUMAN tasks.
     *
     * <p>Extracts key-value fields from the human output. If the output is already a structured
     * JSON object, captures all fields (except internal ones like {@code __humanTaskDefinition}).
     * If it's a string, flags for LLM normalization.
     */
    public static String graphNodeValidateScript() {
        return iife(
                "  var raw = $.human_output;"
                        + "  if (!raw) return {needs_normalize: true, raw_text: '', fields: {}};"
                        + "  var raw_text;"
                        + "  if (typeof raw === 'string') { raw_text = raw; }"
                        + "  else if (typeof raw.result === 'string') { raw_text = raw.result; }"
                        + "  else { var p = []; for (var k in raw) { if (k !== '__humanTaskDefinition' && k !== 'response_schema'"
                        + "      && k !== 'response_ui_schema' && k !== '_prompt' && k !== 'state')"
                        + "      p.push(k + ': ' + JSON.stringify(raw[k])); }"
                        + "    raw_text = p.join(', '); }"
                        +
                        // Check if raw is a structured object with user-provided fields
                        "  if (typeof raw === 'object') {"
                        + "    var fields = {}; var hasFields = false;"
                        + "    for (var k in raw) {"
                        + "      if (k === '__humanTaskDefinition' || k === 'response_schema'"
                        + "          || k === 'response_ui_schema' || k === '_prompt' || k === 'state') continue;"
                        + "      fields[k] = raw[k]; hasFields = true;"
                        + "    }"
                        + "    if (hasFields) {"
                        + "      return {needs_normalize: false, fields: fields, raw_text: raw_text};"
                        + "    }"
                        + "  }"
                        + "  return {needs_normalize: true, raw_text: raw_text, fields: {}};");
    }

    /**
     * Merge validated/normalized human output into graph state.
     *
     * <p>Takes the validated fields (or LLM-normalized JSON), merges them into the previous graph
     * state, and returns the updated state.
     */
    public static String graphNodeProcessScript() {
        return iife(
                "  var validated = $.validated;"
                        + "  var normalized = $.normalized;"
                        + "  var state = $.previousState || {};"
                        + "  var fields;"
                        + "  if (validated && !validated.needs_normalize) {"
                        + "    fields = validated.fields || {};"
                        + "  } else if (normalized) {"
                        +
                        // normalized is LLM output — parse if string
                        "    if (typeof normalized === 'string') {"
                        + "      try { fields = JSON.parse(normalized); } catch(e) { fields = {}; }"
                        + "    } else { fields = normalized; }"
                        + "  } else { fields = {}; }"
                        +
                        // Merge fields into state
                        "  for (var k in fields) {"
                        + "    if (k !== '__humanTaskDefinition') state[k] = fields[k];"
                        + "  }"
                        + "  return {state: state, result: JSON.stringify(state)};");
    }

    /** Build approval check script for tool approval flow. */
    public static String approvalCheckScript() {
        return iife(
                "  var validated = $.validated;"
                        + "  var normalized = $.normalized;"
                        + "  var data = (validated && !validated.needs_normalize) ? validated : (normalized || {});"
                        + "  var extra = (validated && validated.extra) ? validated.extra : {};"
                        + "  return {approved: data.approved === true, reason: data.reason || '', extra: extra};");
    }

    /**
     * JavaScript that defines {@code text(v)}: the text a swarm {@code on_tool_result} rule matches
     * on. A string stays as is. A Java Map or List proxy gets the text of its Java {@code toString}
     * (for example {@code {status=approved}}), because {@code JSON.stringify} turns a proxy into
     * {@code {}}. The script builds that text from the entries itself, because the server's
     * restricted host access does not let scripts call {@code toString}. Other values use JSON.
     */
    private static final String TOOL_RESULT_TEXT_FUNCTION =
            "var javaText=function(v){if(v==null)return 'null';"
                    + "if(typeof v.entrySet==='function'){var parts=[];var it=v.entrySet().iterator();"
                    + "while(it.hasNext()){var e=it.next();"
                    + "parts.push(javaText(e.getKey())+'='+javaText(e.getValue()));}"
                    + "return '{'+parts.join(', ')+'}';}"
                    + "if(typeof v.get==='function'&&typeof v.size==='function'){var items=[];"
                    + "for(var i=0;i<v.size();i++)items.push(javaText(v.get(i)));"
                    + "return '['+items.join(', ')+']';}"
                    + "return String(v);};"
                    + "var text=function(v){if(v==null)return '';if(typeof v==='string')return v;"
                    + "if(v.get||v.entrySet)return javaText(v);"
                    + "try{return JSON.stringify(v);}catch(e){return String(v);}};";

    /**
     * Build the state merge script that collects {@code _state_updates} from all forked tool task
     * outputs, normalizes this turn's tool results, and merges state updates into a single state
     * dict.
     *
     * <p>Reads {@code $.currentState} (the existing workflow variable), {@code $.joinOutput} (the
     * JOIN task output containing this turn's tool results) and {@code $.toolResultRules} (a swarm
     * parent's {@code on_tool_result} rules for this agent's tools, each with {@code toolName} and
     * {@code resultContains}). Each tool may include {@code _state_updates} in its output; these
     * are shallow-merged onto the base state.
     *
     * <p>The returned {@code toolResults} describe this turn only: {@code name}, {@code
     * taskReferenceName} and {@code size} of each result: the length in characters of its {@link
     * #TOOL_RESULT_TEXT_FUNCTION} text. The result itself stays in the tool task's output. It is
     * copied into {@code output} only when {@code size} is at most {@link
     * #TOOL_RESULT_INLINE_LIMIT}. {@code matched} lists the {@code resultContains} of each rule for
     * this tool that the same text contains, ignoring case, so a swarm handoff sees every match
     * whatever the result size. A turn thus adds about one {@link #TOOL_RESULT_INLINE_LIMIT} per
     * tool to the variable, and Conductor caps all variables at 256 KB together with no offload.
     * The LLM sees every result through the conversation history.
     */
    public static String stateMergeScript() {
        return iife(
                "  var base = $.currentState || {};"
                        + "  var joinOutput = $.joinOutput || {};"
                        + "  var toolResults = [];"
                        + "  "
                        + TOOL_RESULT_TEXT_FUNCTION
                        // Rules arrive as a Java List of Maps, or as an empty list outside a swarm.
                        + "  var count = function(l) { if (l == null || l.entrySet) return 0; return l.size ? Number(l.size()) : (l.length || 0); };"
                        + "  var field = function(o, k) { return o == null ? null : (o.get ? o.get(k) : o[k]); };"
                        + "  var rules = $.toolResultRules;"
                        + "  var ruleCount = count(rules);"
                        + "  for (var key in joinOutput) {"
                        + "    var taskOut = joinOutput[key] || {};"
                        + "    var rawOutput = taskOut._agent_tool_output || taskOut;"
                        + "    var toolName = taskOut._agent_tool_name || rawOutput._agent_tool_name || key.replace(/_[0-9]+$/, '');"
                        + "    var shown = text(rawOutput);"
                        + "    var entry = {"
                        + TOOL_RESULT_NAME
                        + ": String(toolName), taskReferenceName: String(key), size: shown.length};"
                        // The limit counts text characters; the stored JSON can be somewhat
                        // longer, because of its quotes and escapes.
                        + "    if (shown.length <= "
                        + TOOL_RESULT_INLINE_LIMIT
                        + ") entry.output = rawOutput;"
                        + "    var matched = []; var lower = null;"
                        + "    for (var ri = 0; ri < ruleCount; ri++) {"
                        + "      var rule = rules.get ? rules.get(ri) : rules[ri];"
                        + "      if (String(field(rule, '"
                        + TOOL_RESULT_RULE_TOOL_NAME
                        + "')) !== String(toolName)) continue;"
                        + "      var wanted = String(field(rule, '"
                        + TOOL_RESULT_RULE_RESULT_CONTAINS
                        + "'));"
                        + "      if (lower === null) lower = shown.toLowerCase();"
                        + "      if (lower.indexOf(wanted.toLowerCase()) >= 0 && matched.indexOf(wanted) < 0) matched.push(wanted);"
                        + "    }"
                        + "    if (matched.length > 0) entry."
                        + TOOL_RESULT_MATCHED
                        + " = matched;"
                        + "    toolResults.push(entry);"
                        + "    var updates = rawOutput._state_updates || taskOut._state_updates;"
                        + "    if (updates) {"
                        + "      for (var k in updates) {"
                        + "        var bv = base[k]; var uv = updates[k];"
                        + "        if (Array.isArray(bv) && Array.isArray(uv)) {"
                        +
                        // Array merge: concat unique items from update that aren't in base
                        "          for (var i = 0; i < uv.length; i++) {"
                        + "            var found = false;"
                        + "            for (var j = 0; j < bv.length; j++) {"
                        + "              if (JSON.stringify(bv[j]) === JSON.stringify(uv[i])) { found = true; break; }"
                        + "            }"
                        + "            if (!found) bv.push(uv[i]);"
                        + "          }"
                        + "        } else { base[k] = uv; }"
                        + "      }"
                        + "    }"
                        + "  }"
                        + "  return {mergedState: base, toolResults: toolResults};");
    }

    /**
     * Build a JavaScript snippet that checks whether all required tools have been called. Scans the
     * loop output for completed task reference names containing each required tool name.
     */
    public static String requiredToolsCheckScript(List<String> requiredTools) {
        StringBuilder sb = new StringBuilder();
        sb.append("(function() {");
        sb.append("  var required = ").append(toJson(requiredTools)).append(";");
        sb.append("  var output = $.completedTaskNames;");
        sb.append("  var outputStr = JSON.stringify(output);");
        sb.append("  var missing = [];");
        sb.append("  for (var i = 0; i < required.length; i++) {");
        sb.append("    if (outputStr.indexOf(required[i]) < 0) missing.push(required[i]);");
        sb.append("  }");
        sb.append("  if (missing.length > 0) {");
        sb.append("    return { satisfied: false, missing: missing,");
        sb.append(
                "             message: 'You MUST call these tools before completing: ' + missing.join(', ') };");
        sb.append("  }");
        sb.append("  return { satisfied: true };");
        sb.append("})()");
        return sb.toString();
    }

    // ── Context passing helpers ──────────────────────────────

    /**
     * Null-coalescing script: returns {@code $.ctx} if truthy, else empty object. Used for INLINE
     * tasks that resolve context with null fallback. Input: {@code ctx} → the reference to resolve
     * (e.g. {@code ${workflow.input.context}}). Output: {@code result} → the resolved context dict.
     */
    public static String nullCoalesceScript() {
        return iife("return $.ctx || {};");
    }

    /**
     * Flat-merge context script: merges child context into parent context. Used after each
     * sequential sub-workflow step. Input: {@code parent} → parent context, {@code child} → child
     * output.context. Output: merged context dict.
     */
    public static String flatMergeContextScript() {
        // Java Map interop: for-in iterates entries but hasOwnProperty checks
        // Java object properties (not map entries). Use .get(k) for values.
        return iife(
                "var parent = $.parent || {};"
                        + "var child = $.child || {};"
                        + "var merged = {};"
                        + "for (var k in parent) { var v = parent.get ? parent.get(k) : parent[k]; if (v != null) merged[k] = '' + v; }"
                        + "for (var k in child) { var v = child.get ? child.get(k) : child[k]; if (v != null) merged[k] = '' + v; }"
                        + "return merged;");
    }

    /**
     * Context injection script: builds the state/signals prefix for the user prompt.
     *
     * <p>Returns ONLY the context prefix (state JSON + signals), with a trailing {@code "\n\n"}
     * separator when the prefix is non-empty so the caller can append the base prompt without
     * injecting a separator literal. The caller concatenates via Conductor template resolution as
     * {@code ${ctx_inject.output.result}${workflow.input.prompt}} (no literal separator). When
     * state and signals are both empty, this returns the empty string — so the LLM sees the prompt
     * unchanged, not a {@code "\n\n<prompt>"} leading-whitespace artifact that would shift token
     * alignment at temperature 0.
     *
     * <p>This split avoids storing the full prompt (which never changes) in every iteration's task
     * output, reducing workflow payload by ~N × prompt_size.
     *
     * <p>Tool results are not part of the prefix: the chat completion mapper rebuilds every tool
     * call and result of the conversation from the executed tasks.
     *
     * <p>Input: {@code state} → the _agent_state dict, {@code signals} → signal injection string,
     * {@code maxSize} → max total context bytes, {@code maxValueSize} → max per-value bytes.
     *
     * <p>Output: the context prefix string with trailing {@code "\n\n"} (or empty).
     */
    public static String contextInjectionScript() {
        return iife(
                // GraalJS interop: Conductor passes workflow variables as raw Java
                // LinkedHashMap objects. Object.keys() returns Java method names,
                // JSON.stringify() returns "{}". However for-in DOES iterate map
                // entries. Do NOT use hasOwnProperty — it checks Java object
                // properties, not map entries. Use state.get(k) for value access
                // since bracket notation may not work for Java Maps.
                "var rawState = $.state;"
                        + "var signals = $.signals || '';"
                        + "if (!rawState && !signals) return '';"
                        + "var maxSize = $.maxSize || 32768;"
                        + "var maxValueSize = $.maxValueSize || 4096;"
                        // Collect map entries via for-in (works on Java Maps in GraalJS)
                        + "var state = {};"
                        + "if (rawState) {"
                        + "  for (var k in rawState) {"
                        + "    var v = rawState.get(k);"
                        + "    if (v != null) state[k] = '' + v;"
                        + "  }"
                        + "}"
                        + "var keys = Object.keys(state);"
                        // Per-value truncation
                        + "var truncated = {};"
                        + "for (var i = 0; i < keys.length; i++) {"
                        + "  var k = keys[i]; var s = state[k];"
                        + "  if (s.length > maxValueSize) {"
                        + "    truncated[k] = s.substring(0, maxValueSize) + '[truncated]';"
                        + "  } else { truncated[k] = s; }"
                        + "}"
                        // Total size budget — drop oldest keys if over
                        + "var json = JSON.stringify(truncated);"
                        + "var tKeys = Object.keys(truncated);"
                        + "while (json.length > maxSize && tKeys.length > 0) {"
                        + "  delete truncated[tKeys.shift()];"
                        + "  json = JSON.stringify(truncated);"
                        + "}"
                        // Build prefix: signals (if any) + context (if any).
                        // Trailing '\n\n' is part of the prefix so the message
                        // template can be ${ctx.result}${prompt} without
                        // injecting a leading-whitespace artifact when empty.
                        + "var parts = [];"
                        + "if (signals) { parts.push('[SIGNALS]\\n' + signals + '\\n[/SIGNALS]'); }"
                        + "if (Object.keys(truncated).length > 0) {"
                        + "  parts.push('Context:\\n```json\\n' + JSON.stringify(truncated, null, 2) + '\\n```');"
                        + "}"
                        + "if (parts.length === 0) return '';"
                        + "return parts.join('\\n\\n') + '\\n\\n';");
    }

    /**
     * Namespaced parallel merge script: merges parent context with each child's context namespaced
     * under its agent name. Input: {@code parentCtx} → parent context, {@code agentNames} → array
     * of names, {@code child_0}, {@code child_1}, ... → each child's output.context. Output: merged
     * context with child contexts namespaced.
     */
    public static String namespacedMergeContextScript() {
        return iife(
                "var parent = $.parentCtx || {};"
                        + "var merged = {};"
                        + "for (var k in parent) { var v = parent.get ? parent.get(k) : parent[k]; if (v != null) merged[k] = '' + v; }"
                        + "var agents = $.agentNames || [];"
                        + "for (var i = 0; i < agents.length; i++) {"
                        + "  merged[agents[i]] = $['child_' + i] || {};"
                        + "}"
                        + "return merged;");
    }

    /**
     * Extract a JSON plan from the planner's output.
     *
     * <p>Handles two cases:
     *
     * <ol>
     *   <li>The LLM returned a JSON object directly (no markdown) — detected by checking if {@code
     *       $.rawResult} is an object with a {@code steps} key.
     *   <li>The LLM returned Markdown with an embedded {@code ```json} fence — extracted via regex
     *       from {@code $.coercedResult} (the stringified version).
     * </ol>
     *
     * <p>Input: {@code $.rawResult} — the raw sub-workflow result (may be Java Map), {@code
     * $.coercedResult} — the stringified version, {@code $.planReaderContent} — optional content
     * from plan_source tool (deterministic fallback).
     *
     * <p>Output: {@code {plan_json: "<JSON string>", markdown_plan: "<full text>"}} Returns {@code
     * plan_json: null} when no valid plan is found.
     */
    public static String extractJsonFenceScript() {
        return iife(
                // Helper: convert a Java Map / JS object to a proper JS object
                // GraalJS Java Maps don't serialize with JSON.stringify, so we
                // manually copy entries into a plain JS object.
                "function toJS(obj) {"
                        + "  if (obj == null) return null;"
                        + "  if (typeof obj !== 'object') return obj;"
                        + "  if (Array.isArray(obj)) {"
                        + "    var arr = []; for (var i = 0; i < obj.length; i++) arr.push(toJS(obj[i])); return arr;"
                        + "  }"
                        + "  var out = {};"
                        + "  var keys = obj.keySet ? obj.keySet().toArray() : Object.keys(obj);"
                        + "  for (var i = 0; i < keys.length; i++) {"
                        + "    var k = keys[i]; var v = obj.get ? obj.get(k) : obj[k];"
                        + "    out[k] = toJS(v);"
                        + "  }"
                        + "  return out;"
                        + "}"

                        // Helper: scan ``text`` from ``openIdx`` (at a ``{``) and return the
                        // index of the matching ``}``, accounting for string literals so
                        // braces inside string values don't miscount. Returns -1 if no
                        // matching brace is found. Handles backslash-escaped quotes.
                        + "function findMatchingBrace(text, openIdx) {"
                        + "  var depth = 0;"
                        + "  var inStr = false;"
                        + "  var prev = '';"
                        + "  for (var ci = openIdx; ci < text.length; ci++) {"
                        + "    var cc = text[ci];"
                        + "    if (inStr) {"
                        + "      if (cc === '\\\\') { prev = (prev === '\\\\') ? '' : '\\\\'; }"
                        + "      else if (cc === '\"' && prev !== '\\\\') { inStr = false; prev = ''; }"
                        + "      else { prev = cc; }"
                        + "    } else {"
                        + "      if (cc === '\"') { inStr = true; prev = ''; }"
                        + "      else if (cc === '{') { depth++; }"
                        + "      else if (cc === '}') { depth--; if (depth === 0) return ci; }"
                        + "    }"
                        + "  }"
                        + "  return -1;"
                        + "}"

                        // Case 0 (highest priority): static_plan from workflow input.
                        // The SDK's ``runtime.run(harness, plan=...)`` plumbs a
                        // user-supplied plan dict/Plan into ``workflow.input.static_plan``;
                        // the planner LLM still runs (the workflow shape is fixed at
                        // compile time) but its output is ignored. This makes
                        // deterministic plans first-class — no more plan_source tool
                        // dance to inject a fixed plan.
                        + "var sp = $.staticPlan;"
                        + "if (sp != null) {"
                        + "  if (typeof sp === 'object') {"
                        + "    var hasStepsSp = false;"
                        + "    try { hasStepsSp = sp.steps != null || (sp.get && sp.get('steps') != null); } catch(e) {}"
                        + "    if (hasStepsSp) {"
                        + "      var planSp = toJS(sp);"
                        + "      return {plan_json: JSON.stringify(planSp), markdown_plan: '[static plan]'};"
                        + "    }"
                        + "  } else if (typeof sp === 'string' && sp.length > 2) {"
                        + "    try {"
                        + "      var parsedSp = JSON.parse(sp);"
                        + "      if (parsedSp && parsedSp.steps) {"
                        + "        return {plan_json: JSON.stringify(parsedSp), markdown_plan: '[static plan]'};"
                        + "      }"
                        + "    } catch(e) {}"
                        + "  }"
                        + "}"

                        // Case 1: rawResult is already a plan object (has "steps" key)
                        // markdown_plan is the original planner text when available — the
                        // fallback agent benefits from seeing the LLM's actual prose, not a
                        // re-stringified pretty-print of the parsed object.
                        + "var raw = $.rawResult;"
                        + "if (raw != null && typeof raw === 'object') {"
                        + "  var hasSteps = false;"
                        + "  try { hasSteps = raw.steps != null || (raw.get && raw.get('steps') != null); } catch(e) {}"
                        + "  if (hasSteps) {"
                        + "    var plan = toJS(raw);"
                        + "    var origText = ($.coercedResult && String($.coercedResult).length > 0) ? String($.coercedResult) : JSON.stringify(plan);"
                        + "    return {plan_json: JSON.stringify(plan), markdown_plan: origText};"
                        + "  }"
                        + "}"

                        // Case 2: coercedResult is a JSON string (the LLM output was pure JSON
                        // text)
                        + "var coerced = $.coercedResult || '';"
                        + "if (typeof coerced === 'string' && coerced.length > 2) {"
                        + "  try {"
                        + "    var parsed = JSON.parse(coerced);"
                        + "    if (parsed && parsed.steps) {"
                        + "      return {plan_json: JSON.stringify(parsed), markdown_plan: coerced};"
                        + "    }"
                        + "  } catch(e) {}"
                        + "}"

                        // Case 3: coercedResult is Markdown with a ```json fence
                        // Try multiple fence patterns: with/without newlines, with/without space
                        + "var text = String(coerced);"
                        + "var fencePatterns = ["
                        + "  /```json\\s*\\n([\\s\\S]*?)\\n\\s*```/," // standard: ```json\n...\n```
                        + "  /```json\\s*([\\s\\S]*?)```/," // lenient: no newline required
                        + "  /```\\s*\\n(\\{[\\s\\S]*?\\})\\n\\s*```/" // plain fence with JSON
                        // object
                        + "];"
                        + "for (var pi = 0; pi < fencePatterns.length; pi++) {"
                        + "  var fmatch = text.match(fencePatterns[pi]);"
                        + "  if (fmatch) {"
                        + "    try {"
                        + "      var fenced = JSON.parse(fmatch[1].trim());"
                        + "      if (fenced && fenced.steps) {"
                        + "        return {plan_json: JSON.stringify(fenced), markdown_plan: text};"
                        + "      }"
                        + "    } catch(e) {}"
                        + "  }"
                        + "}"

                        // Case 4: Find JSON object with "steps" key anywhere in text via
                        // string-aware brace matching (see findMatchingBrace helper above).
                        + "var stepsIdx = text.indexOf('\"steps\"');"
                        + "if (stepsIdx >= 0) {"
                        + "  var openIdx = text.lastIndexOf('{', stepsIdx);"
                        + "  if (openIdx >= 0) {"
                        + "    var closeIdx = findMatchingBrace(text, openIdx);"
                        + "    if (closeIdx > openIdx) {"
                        + "      try {"
                        + "        var extracted = JSON.parse(text.substring(openIdx, closeIdx + 1));"
                        + "        if (extracted && extracted.steps) {"
                        + "          return {plan_json: JSON.stringify(extracted), markdown_plan: text};"
                        + "        }"
                        + "      } catch(e) {}"
                        + "    }"
                        + "  }"
                        + "}"

                        // Case 5: planReaderContent — deterministic fallback from plan_source tool
                        // If the planner text failed extraction, try the external source content.
                        + "var readerText = $.planReaderContent ? String($.planReaderContent) : '';"
                        + "if (readerText && readerText.length > 2) {"
                        // 5a: direct JSON parse
                        + "  try {"
                        + "    var rParsed = JSON.parse(readerText);"
                        + "    if (rParsed && rParsed.steps) {"
                        + "      return {plan_json: JSON.stringify(rParsed), markdown_plan: readerText};"
                        + "    }"
                        + "  } catch(e) {}"
                        // 5b: ```json fence in reader content
                        + "  for (var ri = 0; ri < fencePatterns.length; ri++) {"
                        + "    var rmatch = readerText.match(fencePatterns[ri]);"
                        + "    if (rmatch) {"
                        + "      try {"
                        + "        var rfenced = JSON.parse(rmatch[1].trim());"
                        + "        if (rfenced && rfenced.steps) {"
                        + "          return {plan_json: JSON.stringify(rfenced), markdown_plan: readerText};"
                        + "        }"
                        + "      } catch(e) {}"
                        + "    }"
                        + "  }"
                        // 5c: string-aware brace-matching in reader content (uses the
                        // same findMatchingBrace helper as Case 4 — keeps both extraction
                        // paths in sync for braces inside string values).
                        + "  var rStepsIdx = readerText.indexOf('\"steps\"');"
                        + "  if (rStepsIdx >= 0) {"
                        + "    var rOpenIdx = readerText.lastIndexOf('{', rStepsIdx);"
                        + "    if (rOpenIdx >= 0) {"
                        + "      var rCloseIdx = findMatchingBrace(readerText, rOpenIdx);"
                        + "      if (rCloseIdx > rOpenIdx) {"
                        + "        try {"
                        + "          var rExtracted = JSON.parse(readerText.substring(rOpenIdx, rCloseIdx + 1));"
                        + "          if (rExtracted && rExtracted.steps) {"
                        + "            return {plan_json: JSON.stringify(rExtracted), markdown_plan: readerText};"
                        + "          }"
                        + "        } catch(e) {}"
                        + "      }"
                        + "    }"
                        + "  }"
                        + "}"

                        // Nothing found
                        + "return {plan_json: null, markdown_plan: text};");
    }
}
