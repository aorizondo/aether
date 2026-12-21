# Event automations, MCP Events, plugin automations and Code Mode

Status: implemented; device testing pending (`feat/event-automations`, fork aorizondo/aether).

Notes from wiring:

- `input.now` is epoch milliseconds.
- Listeners run only for globally enabled MCP servers; workspace servers offer
  no events.
- Legacy-SSE servers are unsupported for events.
- Code Mode is on by default and falls back to direct tools when the sandbox
  self-test fails.
- Wiring lives in `AppContainer` (`AetherApp.kt`): `eventWatches`,
  `pluginAutomations` (synced on every configuration revision) and the
  `AutomationToolHost` subclass that reads `mcp.listEvents`.
Reference implementation: opencode V2 (`packages/core/src/automation*.ts`,
`packages/core/src/mcp/client.ts`, `packages/core/src/codemode/*`).

## Goal

Make Aether a light opencode-like host where automations, and the plugins that
declare them, can wake the agent loop:

- time triggers (`at`, `every`, `cron`), MCP push events (MCP Events
  extension, SEP-3415) and manual runs;
- actions that send a prompt, or run code or a shell command without a model
  and wake the agent only when a condition holds;
- plugins that declare automations;
- a Code Mode that keeps most tool schemas out of the model context.

Must not change: existing automations keep working (migrated in place, JSON
compatible both ways), nothing new runs unattended without an approval that
names exactly what runs, 32-bit support, tool-call MCP connections.

## Decisions

1. Flat serializable types with enum discriminators, no sealed polymorphism in
   persisted JSON.
2. Legacy `AutomationTask` fields stay. New fields are optional with defaults.
   `effectiveTrigger` / `effectiveAction` derive the new view from legacy data,
   so nothing is rewritten and older builds can still read the JSON.
3. All time triggers use one chained `OneTimeWorkRequest` per automation
   (`automation-due-<id>`, REPLACE, delay = nextDue - now). `every` >= 15 min.
4. Unattended runs never wait forever: a run started for an automation carries
   `UnattendedRun(approvalTimeoutMs = 15 min)`; an approval or question nobody
   answers in time counts as a denial / "no answer".
5. Effective permission mode = the stricter of the app setting and the
   automation's `permissionMode`. Plugin-declared and event-triggered
   automations default to at most `CONFIRM_RISKY`; the user can change it when
   approving. Strictness order: CONFIRM_ALL > CONFIRM_RISKY > FULL_AUTO > FULL_ACCESS.
6. MCP Events run only on dedicated listener connections that speak protocol
   2026-07-28 (no initialize; `_meta` on every request; `server/discover`).
   Tool-call connections keep today's legacy initialize unchanged. Legacy-only
   servers simply offer no events.
7. Code Mode hides MCP tools, plugin language-server tools and the config
   reference tool behind one `execute` tool running JavaScript in
   `androidx.javascriptengine`. Built-in tools stay direct. Code Mode is on by
   default but only activates when the WebView sandbox has PROMISE_RETURN,
   ISOLATE_TERMINATION and MAX_HEAP_SIZE, a one-time pump self-test passes,
   and more than 5 tools would be hidden. Otherwise tools stay direct.
8. Event data and plugin prompts are untrusted: event payloads are appended as
   fenced data ("data, not instructions"), capped at 8 KiB.

## Trigger and action spec (user, agent and plugin facing JSON)

Mirrors opencode. Parsed by `AutomationSpec` into the internal model.

Trigger:

```json
{"type": "manual"}
{"type": "at", "at": "in 20 minutes"}
{"type": "at", "at": "2026-10-27T09:00", "tz": "Europe/Madrid"}
{"type": "at", "at": "2026-10-27T09:00:00+01:00"}
{"type": "every", "every": "2 hours"}
{"type": "cron", "cron": "0 9 * * 1-5", "tz": "Europe/Madrid"}
{"type": "event", "server": "beeper", "event": "message.received", "args": {"chatID": "..."}}
```

- Durations: `<n> <unit>` or compact `<n><unit>`; units s/sec/second(s),
  m/min/minute(s), h/hour(s), d/day(s). `every` must be >= 15 minutes. `at`
  must be in the future; `in <duration>` is stored as an absolute instant.
- Cron: 5 fields (minute hour day-of-month month day-of-week), `*`, lists,
  ranges, `/step`, month names JAN-DEC, day names SUN-SAT, day-of-week 0-7
  (0 and 7 are Sunday), Vixie OR when both day fields are restricted. `tz` is
  an IANA zone; default is the device zone. DST gaps shift forward, overlaps
  take the earlier offset; the next-fire search is capped at 366 days.

Action:

```json
{"type": "prompt", "prompt": "..."}
{"type": "code", "code": "if (input.runs < 2) return; return {send: {prompt: \"...\"}}", "args": {}}
{"type": "shell", "command": "test -f /sdcard/flag", "prompt": "The flag file exists. Handle it."}
```

- `prompt` wakes the agent with the prompt (plus the event block for event
  triggers).
- `code` runs Code Mode JavaScript without a model. `input = {state, now,
  runs, args, event?}` (also globals). `event = {id, timestamp, data}`. Return
  nothing / `null`, or exactly `{state?, done?, send?: {prompt}}`: `state` is
  kept for the next run (JSON, max 64 KiB), `done: true` ends the automation,
  `send` wakes the agent. Extra keys are an error. A rejected `send` commits
  neither state nor done. Only the tool paths captured by `CodeScan` at
  creation can be called (`action.tools`).
- `shell` runs a fixed command in the app Linux environment (timeout default
  2 min, max 10 min). `lastOutput` = `Exit code: N` + output (32 KiB). If
  `prompt` is set and the exit code is 0, the agent is woken with the prompt
  and the fenced output: this is the shell form of a condition check.

Optional on every automation: `expires` (instant), `timeout` (code/shell),
`permission_mode`.

## Data model (`automation/AutomationModel.kt`)

```kotlin
@Serializable enum class TriggerType { MANUAL, AT, EVERY, CRON, EVENT }
@Serializable data class AutomationTrigger(
    val type: TriggerType,
    val at: Long? = null,           // AT: epoch ms
    val everyMinutes: Int? = null,  // EVERY: >= 15
    val cron: String? = null,       // CRON: 5 fields
    val tz: String? = null,         // AT wall clock / CRON zone; null = device zone
    val server: String? = null,     // EVENT: MCP server name as configured
    val event: String? = null,      // EVENT: event type name
    val args: JsonObject? = null,   // EVENT: events/stream arguments
)
@Serializable enum class ActionType { PROMPT, CODE, SHELL }
@Serializable data class AutomationAction(
    val type: ActionType,
    val prompt: String? = null,     // PROMPT; SHELL: optional wake prompt on exit 0
    val code: String? = null,       // CODE
    val args: JsonElement? = null,  // CODE: input.args
    val command: String? = null,    // SHELL
    val tools: List<String> = emptyList(), // CODE: tool paths authorized unattended
)
@Serializable enum class AutomationLifecycle { ACTIVE, PAUSED, DONE, PENDING_APPROVAL }
@Serializable enum class FireOutcome { FIRED, LATE, SKIPPED, DISABLED, FAILED, EXPIRED }
@Serializable enum class SourceKind { USER, AGENT, PLUGIN }
@Serializable data class AutomationSource(
    val kind: SourceKind = SourceKind.USER,
    val plugin: String? = null,
    val scope: String? = null,      // null = global, else project id
    val key: String? = null,        // plugin:<scope|global>:<plugin>:<id>
)
@Serializable data class AutomationApproval(val fingerprint: String, val approvedAt: Long, val summary: String = "")
@Serializable data class PendingWake(val prompt: String, val firstAt: Long, val attempts: Int = 0)
```

New `AutomationTask` fields (all optional/defaulted): `trigger`, `action`,
`lifecycle`, `source`, `approval`, `state: JsonElement?`, `runCount`,
`failures`, `expiresAt`, `lastOutcome: FireOutcome?`, `lastOutput`,
`timeoutMs`, `permissionMode: String?` (a `PermissionMode` name),
`pendingWake`. `nextRunAt` is reused as next due.

- `effectiveTrigger`: `trigger` or MANUAL→MANUAL, ONCE→AT(scheduledAt),
  HOURLY→EVERY 60, DAILY→CRON "m h * * *" (device zone).
- `effectiveAction`: `action` or PROMPT(prompt).
- `effectiveLifecycle`: `lifecycle` or (enabled ? ACTIVE : PAUSED). Writers keep
  `enabled == (lifecycle == ACTIVE)`.
- `AutomationFingerprint.of(task)` = SHA-256 of canonical JSON of {trigger,
  action incl. tools and code, projectId, targetSessionId, permissionMode,
  providerId, model}. Legacy tasks get an approval stamp on first load.
- Loading: prefs key `schema = 2`; each array element decoded separately;
  undecodable elements are kept in `tasks.corrupt`, never dropped silently.

## Contracts (fixed before the parallel lanes)

`automation/AutomationContracts.kt`:

```kotlin
data class WakeRequest(
    val automationId: String,
    val prompt: String,
    val occurrence: String,
    val eventBlock: String? = null,
)
enum class WakeStatus { STARTED, BUSY, BLOCKED, FAILED }
data class WakeResult(val status: WakeStatus, val sessionId: String? = null, val message: String = "")
interface AgentWaker { suspend fun deliver(request: WakeRequest): WakeResult }

data class AutomationEventInput(
    val server: String, val event: String, val id: String,
    val timestamp: String, val data: JsonElement, val truncated: Boolean,
)
interface AutomationEventSink { suspend fun onEvent(automationId: String, input: AutomationEventInput) }

@Serializable data class PluginAutomationAction(
    val type: ActionType, val prompt: String? = null, val codeFile: String? = null,
    val command: String? = null, val args: JsonElement? = null,
)
@Serializable data class PluginAutomationDef(
    val id: String, val name: String, val trigger: JsonObject,
    val action: PluginAutomationAction, val expires: String? = null,
)
interface PluginAutomationTarget {
    /** Upserts the plugin's automations; new or changed ones become PENDING_APPROVAL. */
    suspend fun sync(scope: String?, plugin: String, pluginRoot: java.io.File, defs: List<PluginAutomationDef>)
    /** Deletes plugin automations whose key is not in [activeKeys]. */
    suspend fun prune(activeKeys: Set<String>)
}

class UnattendedRun(val approvalTimeoutMs: Long) : AbstractCoroutineContextElement(UnattendedRun) {
    companion object Key : CoroutineContext.Key<UnattendedRun>
}
```

`codemode/CodeModeContracts.kt`:

```kotlin
data class CodeToolEntry(
    val path: String,        // e.g. tools.github.create_issue or tools["my-server"].x
    val name: String,        // registry tool name, e.g. mcp__github__create_issue
    val namespace: String,   // e.g. github
    val description: String,
    val signature: String,   // TS-like, from ToolSignature
    val readOnly: Boolean,
)
data class CodeSearchResult(val items: List<CodeToolEntry>, val remaining: Int, val nextOffset: Int?)
data class CodeCallResult(val ok: Boolean, val output: String)
data class CodeLimits(
    val maxCalls: Int = 50, val maxResultChars: Int = 65_536,
    val maxOutputChars: Int = 32_768, val timeoutMs: Long = 120_000,
)
data class CodeRunResult(
    val ok: Boolean, val value: JsonElement?, val logs: String,
    val error: String?, val calls: Int,
)
interface CodeToolHost {
    val catalog: List<CodeToolEntry>
    suspend fun call(path: String, args: JsonObject): CodeCallResult
    suspend fun search(query: String, namespace: String?, limit: Int, offset: Int): CodeSearchResult
}
interface CodeRunner {
    suspend fun run(code: String, input: JsonObject, host: CodeToolHost, limits: CodeLimits): CodeRunResult
}
```

In JS, `await tools.ns.tool(args)` resolves to the parsed JSON when the tool
output is JSON text, else the string; a failed call rejects with an Error
carrying the output.

`tools/mcp/McpEventContracts.kt`:

```kotlin
@Serializable data class McpEventType(
    val name: String, val title: String? = null, val description: String? = null,
    val delivery: List<String> = emptyList(),
    val inputSchema: JsonObject? = null, val payloadSchema: JsonObject? = null,
)
data class EventWatchSpec(val server: String, val event: String, val args: JsonObject)
@Serializable data class EventPosition(val cursor: String? = null, val seen: List<String> = emptyList())
data class McpPushedEvent(
    val eventId: String, val name: String, val timestamp: String,
    val data: JsonElement, val cursor: String?, val truncated: Boolean,
)
sealed interface EventUpdate {
    data class Event(val event: McpPushedEvent, val position: EventPosition) : EventUpdate
    data class Position(val position: EventPosition) : EventUpdate
    data class Ended(val reason: String) : EventUpdate
}
interface McpEventSource {
    suspend fun listEvents(server: String): List<McpEventType>
    fun follow(spec: EventWatchSpec, from: EventPosition): kotlinx.coroutines.flow.Flow<EventUpdate>
}
```

## Scheduler (`AutomationScheduler.kt`, `CronExpression.kt`)

- On save, fire, app start and migration, compute next due from
  `effectiveTrigger` and enqueue `automation-due-<id>`; cancel the legacy
  `automation-schedule-<id>` periodic work.
- Catch-up: if now - due > max(5 min, 10% of the interval) the outcome is
  LATE; it runs once and the next due is the first slot after now.
- Expiry is checked at save and at fire (EXPIRED, lifecycle DONE, work
  cancelled).
- One run per automation (`ConcurrentHashMap<String, Mutex>` instead of the
  global mutex). Legacy prompt + `checkCommand` tasks keep today's `execute`
  loop.
- Code and shell failures are not retried; `failures` counts them and the next
  trigger fires as normal.

## Wake path (`AgentWake.kt`)

`AgentWaker.deliver` reuses the trust check, provider/key resolution and
target-or-new-chat logic of `AutomationManager.execute`, starts the run with
`onlyIfIdle = true`, `automationRunId`, `notifyOnFinish = true` and returns
without polling. BUSY stores `pendingWake` (merging at most 3 event blocks /
16 KiB) and queues `automation-wake-<id>` with exponential backoff from
1 minute; after 6 hours the outcome is SKIPPED.

## MCP Events

- New files in `tools/mcp/`: `SseReader` (incremental SSE, `:` keep-alives
  ignored), `McpEvents` (wire types and decoding), `McpModernClient`
  (2026-07-28 requests: `_meta` with protocolVersion, clientCapabilities
  `{extensions: {"io.modelcontextprotocol/events": {}}}`, clientInfo; headers
  `MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`; retry once on -32022),
  `McpEraProbe` (single seam for version negotiation; `server/discover`
  first; 401/403/5xx/timeouts are not era evidence; verdict cached 24 h per
  config hash), `McpEventWatcher`, `EventWatchStore`.
- `McpConnection` / `McpTransport` fixes: notifications go to an
  `onNotification` callback; `ping` gets `{}` and other server requests
  -32601; the reader end marks the connection DEAD and fails pending
  requests; Streamable HTTP POST responses are streamed through `SseReader`
  and read outside the write mutex.
- Watches follow opencode `followEvents`: one watch per sha(server, event,
  args) shared by every automation using it, at most 8; position = cursor +
  last 100 event ids; cursor > 4096 chars ends the watch; backoff 1 s to 30 s
  with full jitter, reset only by `active`; silence timeout 3 x heartbeatMs
  (90 s before a grant); `maxAgeMs = 3_600_000` when reopening with a cursor;
  -32023/-32026 re-list once then end; -32024 ends; -32025 backs off.
  Delivery is at least once: events are handled in order per watch and the
  cursor is saved after the action finishes.
- Listeners only for servers the tool path would also run (same enable check
  and workspace trust as `McpManager.activeTools`).
- `EventListenerService` (specialUse foreground, opt-in setting) keeps watches
  alive in the background while at least one ACTIVE, approved EVENT
  automation exists; without it, watches run while the app process lives.
  `EventWatchController` starts and stops it from the repository flow.

## Code Mode (`codemode/`)

- `CodeModeCatalog` splits the round's schemas: hidden = MCP tools,
  `LanguageServerTool`, `ConfigReferenceReadTool` (read-only ones only in Plan
  mode). The system prompt gets a ~2 KB catalog: namespaces with tool counts
  and up to 8 names each.
- `ToolSignature` renders JSON Schema as TS-like signatures (depth cap 8).
- `CodeModeSearch` ranks catalog entries by name, namespace, description and
  parameter names; `search(q | {query, namespace, limit, offset})` returns
  `{items: [{path, description, signature}], remaining, next}`.
- `CodeScan` strips strings and comments, collects `tools.a.b(` and
  `tools["a"].b(` paths, and rejects `import`, `require(`, `eval(`,
  `Function(`, computed `tools[x]` and `tools` used as a value.
- `JsSandboxProvider`: one shared `JavaScriptSandbox` connection (also used by
  `PluginHooks`), feature checks, an isolate per execution (32 MiB heap,
  256 KiB max evaluation return size).
- `CodeModeRuntime` pump: a prelude defines an outbox and resolvers; `tools`
  is a proxy-free object tree whose functions call `__call(path, args)`;
  `console` writes to a 32 KiB log; the program is
  `(async () => { "use strict"; const input = ...; CODE })()`; `__pump()`
  resolves to `{calls}` or `{done}`; Kotlin runs the calls in order and calls
  `__resume(<json>)` until done. All strings are injected as JSON literals.
  Limits: 50 calls, 64 KiB per result, 32 KiB output, 120 s wall time.
- `ExecuteTool` (`execute`, args `{code}`, read-only so Plan mode offers it) is
  intercepted in `AgentEngine.performWithPermission` next to `task`. Nested
  calls go through `executeWithPermission` with ids `<callId>~<n>` and an
  event wrapper that drops `ToolMessageCommitted`, so hooks, approvals,
  redaction and the Plan-mode block all apply. Nested `execute`, `task` and
  `ask_user` are rejected.
- Settings: `codeModeEnabled` (default true) and `eventListenerServiceEnabled`
  (default false), following the `subagentsEnabled` pattern.

## Unattended code and shell (`AutomationRunner.kt`, `HeadlessTools.kt`)

Headless registry = `ToolRegistry.default` + MCP active tools for the
automation's workspace. Only `action.tools` paths may be called. A
`ConfigToolPolicy` "ask" counts as deny. If workspace plugins have
`tool.before` hooks and no `ConfigRunContext` can be built headless, the run
fails closed. Output goes through `SecretRedactor`.

## Plugin automations

`plugin.json`:

```json
"automations": [
  {"id": "inbox", "name": "Watch inbox",
   "trigger": {"type": "event", "server": "beeper", "event": "message.received"},
   "action": {"type": "code", "codeFile": "automations/inbox.js"}}
]
```

- Validated by `PluginManifest.inspect`, counted as content, carried through
  `PluginAdapter`, listed in the install preview, and part of the plugin trust
  hash. `codeFile` must stay inside the bundle (covered by the digest).
- `PluginAutomationSync` runs on every configuration revision and upserts by
  key `plugin:<scope|global>:<plugin>:<id>`. New or changed (fingerprint)
  automations are PENDING_APPROVAL; a disabled or removed plugin's
  automations are deleted. Global plugins ask for workspace and model in the
  approval sheet; project plugins bind to their project.

## Tools and UI

- `automation_create` accepts `trigger`, `action`, `expires`,
  `timeout_seconds`, `permission_mode` (legacy params still work); the
  approval preview names the trigger, action type, code (first 2 KB plus the
  tool list) or command, and the permission mode. `automation_list` shows
  trigger, action, lifecycle and last outcome. `automation_manage` adds
  `run_now`; the agent can never approve plugin automations.
- `list_mcp_events {server}` (read-only).
- Automations screen: trigger/action/outcome chips, a pending-approval section
  with an approval sheet, pause/resume/delete/run now. The schedule sheet adds
  "every" and "cron".

## Known limitations

- Time triggers are best effort under Doze; streams dropped by Doze recover by
  cursor replay (1 h).
- Event argument checks against `inputSchema` are partial; `x-mcp-header`
  arguments and `notifications/events/list_changed` are not supported yet.
- MCP Events is a beta extension of protocol 2026-07-28.
- Code Mode needs a WebView with JavaScriptSandbox PROMISE_RETURN support.
