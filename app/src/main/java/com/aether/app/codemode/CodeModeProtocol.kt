package com.aether.app.codemode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** One tool call the JavaScript program queued for the host. */
internal data class PumpCall(val id: Int, val path: String, val args: JsonObject)

/** What `__pump` resolved to: calls for the host to run, or the end of the program. */
internal sealed interface PumpMessage {
    data class Calls(val calls: List<PumpCall>) : PumpMessage
    data class Done(val value: JsonElement?, val error: String?, val logs: String) : PumpMessage
}

/**
 * Pure text encoding and decoding for the host and JavaScript sides of Code Mode, kept apart from
 * the Android sandbox so JVM tests cover it. Every dynamic string reaches JavaScript as a JSON
 * literal, never by concatenation into code.
 */
internal object CodeModeProtocol {
    /** The path the `search` global sends to the host; it is not a tool. */
    const val SEARCH_PATH = "__search"
    /** Cap on one call's arguments text inside the sandbox. Binder is shared by concurrent evaluations, so caps stay small. */
    const val ARGS_MAX_CHARS = 100_000
    /** Cap on the returned value text. */
    const val VALUE_MAX_CHARS = 100_000
    /** Cap on the calls sent in one pump message. */
    const val BATCH_MAX_CHARS = 100_000
    /** Cap on the input JSON (event, state) handed to a program: above the 64 KiB state limit plus the other fields. */
    const val INPUT_MAX_CHARS = 128 * 1024
    /** How much of an oversized event payload is kept as text. */
    const val EVENT_PREVIEW_CHARS = 8 * 1024
    /** Longest program text accepted. */
    const val CODE_MAX_CHARS = 100_000

    private val parser = Json

    /**
     * The input, or a smaller one when it exceeds [INPUT_MAX_CHARS]: an oversized `event.data` becomes a
     * marker object with a text preview. Returns null when it is still too big.
     */
    fun fitInput(input: JsonObject): JsonObject? {
        if (input.toString().length <= INPUT_MAX_CHARS) return input
        val event = input["event"] as? JsonObject ?: return null
        val data = event["data"] ?: return null
        val marker = JsonObject(mapOf(
            "truncated" to JsonPrimitive(true),
            "preview" to JsonPrimitive(data.toString().take(EVENT_PREVIEW_CHARS)),
        ))
        val shrunk = JsonObject(input + ("event" to JsonObject(event + ("data" to marker))))
        return shrunk.takeIf { it.toString().length <= INPUT_MAX_CHARS }
    }

    /** A JSON text as a JavaScript expression (U+2028 and U+2029 are escaped for older engines). */
    fun jsLiteral(jsonText: String): String = jsonText.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    fun stringLiteral(value: String): String = jsLiteral(JsonPrimitive(value).toString())

    /** Helpers, the outbox and the `console` shim. Defines no tools. */
    fun prelude(limits: CodeLimits): String = """
var __S = { outbox: [], waiter: null, done: null, pending: {}, next: 1, logs: "", logFull: false, kicking: false };
function __kick() {
  if (__S.kicking) return;
  __S.kicking = true;
  Promise.resolve().then(function () {
    __S.kicking = false;
    var w = __S.waiter;
    if (w && w()) __S.waiter = null;
  });
}
// Tool output that kotlinx accepts but JSON.parse rejects (for example NaN) stays a string.
function __j(t) { try { return JSON.parse(t); } catch (e) { return t; } }
function __fmt(v) {
  if (typeof v === "string") return v;
  if (v instanceof Error) return v.name + ": " + v.message;
  try { var s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }
}
function __log(level) {
  return function () {
    if (__S.logFull) return;
    var parts = [];
    for (var i = 0; i < arguments.length; i++) parts.push(__fmt(arguments[i]));
    var line = (level ? "[" + level + "] " : "") + parts.join(" ") + "\n";
    if (__S.logs.length + line.length > ${limits.maxOutputChars}) {
      __S.logs += line.slice(0, Math.max(0, ${limits.maxOutputChars} - __S.logs.length)) + "\n[log truncated]\n";
      __S.logFull = true;
    } else {
      __S.logs += line;
    }
  };
}
globalThis.console = { log: __log(""), info: __log(""), warn: __log("warn"), error: __log("error") };
function __call(path, args) {
  return new Promise(function (resolve, reject) {
    if (args === undefined || args === null) args = {};
    if (typeof args !== "object" || Array.isArray(args)) { reject(new TypeError("Tool arguments must be an object")); return; }
    var text;
    try { text = JSON.stringify(args); } catch (e) { reject(new TypeError("Tool arguments are not JSON serializable")); return; }
    if (text.length > $ARGS_MAX_CHARS) { reject(new RangeError("Tool arguments are too large")); return; }
    var id = __S.next++;
    __S.pending[id] = { resolve: resolve, reject: reject };
    __S.outbox.push('{"id":' + id + ',"path":' + JSON.stringify(path) + ',"args":' + text + '}');
    __kick();
  });
}
globalThis.search = function (q) {
  var o = typeof q === "string" ? { query: q } : (q && typeof q === "object" ? q : {});
  return __call("$SEARCH_PATH", o);
};
function __tree(entries) {
  var root = Object.create(null);
  entries.forEach(function (e) {
    var node = root, segs = e[0];
    for (var i = 0; i < segs.length - 1; i++) {
      var next = node[segs[i]];
      if (next === undefined) { next = Object.create(null); node[segs[i]] = next; }
      else if (typeof next === "function") return;
      node = next;
    }
    var last = segs[segs.length - 1];
    if (node[last] !== undefined) return;
    var path = e[1];
    node[last] = function (args) { return __call(path, args); };
  });
  return root;
}
function __finish(text) {
  if (__S.done === null) { __S.done = text; __kick(); }
}
function __fail(e) {
  var m;
  try { m = e && e.message !== undefined ? (e.name ? e.name + ": " : "") + e.message : String(e); } catch (x) { m = "Unknown error"; }
  __finish('{"error":' + JSON.stringify(m) + '}');
}
function __succeed(v) {
  var s;
  try { s = v === undefined ? "null" : JSON.stringify(v); if (s === undefined) s = "null"; }
  catch (e) { __fail(new TypeError("The returned value is not JSON serializable")); return; }
  if (s.length > $VALUE_MAX_CHARS) { __fail(new RangeError("The returned value is too large (" + s.length + " characters); return less data")); return; }
  __finish('{"value":' + s + '}');
}
function __flush() {
  var s = __S;
  if (s.outbox.length > 0) {
    var take = 0, size = 0;
    while (take < s.outbox.length && (take === 0 || size + s.outbox[take].length <= $BATCH_MAX_CHARS)) { size += s.outbox[take].length; take++; }
    return '{"calls":[' + s.outbox.splice(0, take).join(",") + ']}';
  }
  if (s.done !== null) return '{"done":' + s.done + ',"logs":' + JSON.stringify(s.logs) + '}';
  return null;
}
function __pump(block) {
  return new Promise(function (resolve) {
    function attempt() { var out = __flush(); if (out === null) return false; resolve(out); return true; }
    if (attempt()) return;
    if (block) { __S.waiter = attempt; return; }
    var chain = Promise.resolve();
    for (var i = 0; i < 64; i++) chain = chain.then(function () {});
    chain.then(function () { if (!attempt()) resolve('{"calls":[]}'); });
  });
}
function __resume(id, ok, value, block) {
  var p = __S.pending[id];
  if (p) { delete __S.pending[id]; if (ok) p.resolve(value); else p.reject(new Error(value)); }
  return __pump(block);
}
""".trimIndent()

    /** Assigns the `tools` global from the catalog's paths. Entries whose path does not parse are skipped. */
    fun toolsScript(catalog: List<CodeToolEntry>): String {
        val entries = JsonArray(catalog.mapNotNull { entry ->
            val segments = CodeToolPath.parse(entry.path)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            JsonArray(listOf(JsonArray(segments.map { JsonPrimitive(it) }), JsonPrimitive(entry.path)))
        })
        return "globalThis.tools = __tree(${jsLiteral(entries.toString())});"
    }

    /** Names of input fields that may become globals: plain identifiers that shadow nothing the runtime defines. */
    fun inputGlobals(input: JsonObject): List<String> =
        input.keys.filter { CodeToolPath.isIdentifier(it) && !it.startsWith("__") && it !in RESERVED_GLOBALS }

    private val RESERVED_GLOBALS = setOf("input", "tools", "search", "console", "globalThis", "undefined", "NaN", "Infinity", "arguments", "eval")

    /**
     * The user's program wrapped so its result or error ends up in the outbox. `input` and its fields
     * are declared in an outer function and the code runs in a nested async function, so the code may
     * declare its own `state`, `now` or `input` without a redeclaration error. The input is parsed with
     * JSON.parse so a "__proto__" key stays an ordinary property.
     */
    fun program(code: String, input: JsonObject): String {
        val globals = inputGlobals(input).joinToString("") { "  const $it = input[${stringLiteral(it)}];\n" }
        return """
(function () {
  const input = JSON.parse(${stringLiteral(input.toString())});
$globals  var run = (async () => {
    "use strict";
${code}
  })();
  run.then(__succeed, __fail);
})();
""".trimIndent()
    }

    /** The one script evaluated first: prelude, tools, program, then a blocking pump. The last expression is its result. */
    fun startScript(code: String, input: JsonObject, catalog: List<CodeToolEntry>, limits: CodeLimits): String =
        prelude(limits) + "\n" + toolsScript(catalog) + "\n" + program(code, input) + "\n__pump(true);"

    fun resumeScript(id: Int, ok: Boolean, literal: String, block: Boolean): String =
        "__resume($id, $ok, $literal, $block);"

    /**
     * A tool result as a JavaScript expression: parsed when the output is a JSON object or array that
     * fits, otherwise the (truncated) text as a string.
     */
    fun resultLiteral(output: String, maxChars: Int): String {
        if (output.length > maxChars) {
            val cut = output.take(maxChars) + "\n...[truncated ${output.length - maxChars} characters]"
            return stringLiteral(cut)
        }
        val trimmed = output.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val parsed = runCatching { parser.parseToJsonElement(trimmed) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) return "__j(${stringLiteral(parsed.toString())})"
        }
        return stringLiteral(output)
    }

    fun decodePump(text: String): PumpMessage {
        if (text.isBlank()) throw IllegalArgumentException("The JavaScript program returned no message")
        val root = runCatching { parser.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: throw IllegalArgumentException("Malformed JavaScript message")
        val calls = root["calls"]
        if (calls is JsonArray) {
            return PumpMessage.Calls(calls.map { item ->
                val obj = item as? JsonObject ?: throw IllegalArgumentException("Malformed tool call")
                val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: throw IllegalArgumentException("Tool call without id")
                val path = (obj["path"] as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("Tool call without path")
                PumpCall(id, path, obj["args"] as? JsonObject ?: JsonObject(emptyMap()))
            })
        }
        val done = root["done"] as? JsonObject ?: throw IllegalArgumentException("Malformed JavaScript message")
        val logs = (root["logs"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val error = (done["error"] as? JsonPrimitive)?.contentOrNull
        val value = done["value"]?.takeIf { it !is JsonNull || error == null }
        return PumpMessage.Done(if (error != null) null else value, error, logs)
    }

    /** The result of the `search` global as JSON text. */
    fun searchResultJson(result: CodeSearchResult): String = JsonObject(mapOf(
        "items" to JsonArray(result.items.map {
            JsonObject(mapOf(
                "path" to JsonPrimitive(it.path),
                "description" to JsonPrimitive(it.description),
                "signature" to JsonPrimitive(it.signature),
            ))
        }),
        "remaining" to JsonPrimitive(result.remaining),
        "next" to (result.nextOffset?.let { JsonPrimitive(it) } ?: JsonNull),
    )).toString()

    fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "\n[truncated ${text.length - max} characters]"
}
