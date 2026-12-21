# App events: the built-in `aether` event source

Status: design (oracle, VERDICT go), follows PR #10 (`repowiki/80-event-automations-and-code-mode.md`).
Lane A (bus, catalog, source, composite routing, device monitor, validation, caps, wording, wiring) is
implemented; lane B (emitters and loop rules) is separate. Nothing was built or run locally; CI is the check.
Adaptations in lane A: `AppEventSource` takes a `DeviceWatchHost` (implemented by `DeviceEventMonitor`) so
tests need no Android; `DeviceEventMonitor` takes a `Flow<NetworkState>` mapped from `AutomationNetwork` in
`AetherApp`; `AutomationToolHost.mcpServerConfigured` lets `list_mcp_events` add the shadow note for a
configured MCP server named `aether`; the event listener notification wording is now generic
("Listening for events").
Branch `feat/app-events`. In-process app events reuse the existing event trigger, approval
(fingerprint) and watch machinery. The user chose the built-in source option.

## Decisions

1. **Server name.** `"aether"` is a reserved event server:
   `{"type":"event","server":"aether","event":"run.finished","args":{...}}`. No new trigger
   type; persisted JSON does not change.
2. **Routing.** `CompositeEventSource` sends server `aether` to an in-process `AppEventSource`
   and every other name to `McpManager`. `EventWatchController` keeps its contract; only the cap
   is split (§3).
3. **Catalog v1:** `run.finished`, `run.failed`, `automation.finished`, `device.charging`,
   `device.network`. `telegram.message.received` is deferred (§1.6).
4. **Loop rules.** Runs started by automations never emit `run.*`. An automation never receives
   its own `automation.finished`. Automation-caused events carry `depth` and are not emitted above
   `MAX_DEPTH = 2`. Each watch is rate-limited.
5. **Delivery.** In-process only; events while the process is dead are lost (documented).
   Cursor = `<epoch>:<seq>`; replay only inside the same process.
6. **Safety.** Same approval, fingerprint and default cap as MCP events (doc 80 decision 5).
   Data fenced and capped at 4 KiB. Plugin automations may use only `device.*`.

## 1. Event catalog v1

Every event: `id = "<epoch>-<seq>"`, `timestamp` ISO-8601 UTC, `data` always has `depth` (int).
Strings that can carry user text are redacted with `SecretRedactor` and cut to the length shown.
The whole `data` object is capped at 4 KiB (`truncated = true` when cut). Arguments are
exact-match filters; unknown keys, wrong types or bad enums are rejected at save time (§3).

| Event | `data` | `args` (all optional) |
|---|---|---|
| `run.finished` | `sessionId, projectId, chatTitle(≤120), kind:"chat"\|"code", mode:"ACT"\|"PLAN", origin:"user"\|"telegram", durationMs, tokens, depth:0` | `sessionId, projectId, kind, origin` |
| `run.failed` | same + `reason(≤500)` | same |
| `automation.finished` | `automationId, title(≤120), trigger:"manual"\|"at"\|"every"\|"cron"\|"event", outcome:"FIRED"\|"LATE"\|"FAILED"\|"SKIPPED", status, message(≤500), sessionId?, depth:1..2` | `automationId, outcome` |
| `device.charging` | `charging:bool, plugged:"ac"\|"usb"\|"wireless"\|"dock"\|"none", batteryPercent, depth:0` | `charging` |
| `device.network` | `connected:bool, unmetered:bool, depth:0` | `connected, unmetered` |

No message text, assistant output or tool output goes into `run.*` data; the agent opens the chat
(`sessionId`) if it needs content.

### 1.1 `run.finished` / `run.failed`

- Built in `agent/RunManager.kt` run `finally` block (~:819-829, where `completed`, `cancelled`,
  `goalPending` are known) through the pure helper `RunEvents.of(...)`, kept in a local.
- `completed` → `run.finished`; `!completed && !cancelled` → `run.failed` with
  `reason = controls.reason ?: live.error` (as ~:773-774). User-cancelled runs emit nothing.
- Nothing when `record.automationRunId != null` (loop rule) or `goalPending` (same rule as the
  finish notification).
- Published in `job.invokeOnCompletion` (~:834-835) right after `jobs.remove`, before the early
  returns, so a wake targeting the same chat is not needlessly BUSY. `appEvents.emit` never
  suspends or throws.
- `origin = "telegram"` when `record.initialPromptId.startsWith("telegram-")`, else `"user"`.
- Subagent follow-up runs (`notifyOnFinish=false`) are real runs of a user chat and emit
  (accepted: possibly two events per turn).

### 1.2 `automation.finished`

- New path: `automation/AutomationRunner.kt` `runNew`, right after `recordHistory` (~:293).
- Legacy path: inside the branch where the legacy run counted as finished (~:189-190).
- Not from precheck records, the "previous run still active" record, or queued-wake delivery in
  `AgentWake` (that fire was already emitted at `runNew`).
- For PROMPT actions it means the agent was started or queued, not that its work is done; doc and
  approval card say so. Automation-started runs emit no `run.*`, so "agent work done" is not
  observable in v1 (accepted gap).

### 1.3 `device.charging`

- Context-registered receiver for `ACTION_POWER_CONNECTED` / `ACTION_POWER_DISCONNECTED` via
  `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`.
- Baseline from the sticky `ACTION_BATTERY_CHANGED` (as `local/DeviceTelemetry.kt:84`) for
  `plugged` and `batteryPercent`; no event for the initial state.
- 5 s debounce, then `distinctUntilChanged` on `charging`.
- Registered only while at least one `device.charging` watch follows (ref-counted in
  `DeviceEventMonitor`).

### 1.4 `device.network`

- Reuse `automation/AutomationNetwork.kt` (`StateFlow` with `connected`, `unmetered`), created in
  `AutomationManager`. No second `NetworkCallback`.
- `state.drop(1).debounce(10 s).distinctUntilChanged()`. A VPN can mask NOT_METERED (document).

### 1.5 Android broadcast facts (stated confidence)

- High: since API 26 manifest receivers for POWER_* are not delivered (targetSdk 36), so context
  registration only, while the process lives.
- High: `CONNECTIVITY_ACTION` is deprecated; the default network callback is right.
- ~85%: `RECEIVER_NOT_EXPORTED` still receives protected system broadcasts.
- ~75%: from Android 14, broadcasts to a cached process are queued/merged until it leaves the
  cached state; without `EventListenerService` (or UI/another FGS) device events may be late.

### 1.6 Deferred: `telegram.message.received`

The Telegram gateway already queues every owner message as an agent prompt (double handling), it
would forward private messages to another chat/model/provider, and there is no clean emit point.
Telegram-started runs are covered by `run.* origin:"telegram"`. v2 proposal: a `telegram.command`
event for a reserved `/auto <text>` command (today "Unknown command"), data
`{requestId, text(≤2 KiB, redacted)}`, reply "Sent to N automations".

## 2. Loop prevention

| Rule | Enforced in |
|---|---|
| R1. Runs with `automationRunId` emit no `run.*` | `RunEvents.of` returns null |
| R2. An automation never receives its own `automation.finished` | `AutomationEventDispatcher` via `AppEvents.excludes` before firing |
| R3. `run.*`/`device.*` depth 0; a fire caused by an `aether` event of depth d emits `automation.finished` with d+1; other fires (timer, manual, MCP) depth 1; depth > `MAX_DEPTH` never published | `AppEvents.depthOf(input)` in `runNew`; cap in `AppEventBus.emit` |
| R4. Token bucket 30 events / 10 min per watch; extra events dropped and counted as `data.missed` on the next delivered event | `AppEventSource.follow` |

Timer fires A (depth 1) → B (depth 2) → A's next finish would be depth 3 and is dropped. `depthOf`
reads `data.depth` only for server `aether`, which MCP servers cannot use (reserved). Depth is never
persisted.

## 3. Integration

- Contract `events/AppEventContracts.kt` (`AppEvents`, `AppEvent`, `AppEventEmitter`), plus
  `var appEvents: AppEventEmitter = AppEventEmitter.None` in `RunManager` and `AutomationManager`,
  set in `AetherApp` like `codeRunner`.
- `CompositeEventSource(app, mcp) : McpEventSource` routes `listEvents`/`follow` for
  `AppEvents.SERVER` to the app source. Used as the `EventWatchController` source and for the
  automation tool host's `mcpEventTypes`. `AppEventBus` is created before `runManager`.
- A configured MCP server named `aether` keeps its tools but its events are shadowed;
  `list_mcp_events {server:"aether"}` returns the app catalog plus a note when such a server exists.
- `list_mcp_events` description: server `aether` lists Aether's built-in app events (catalog with
  `delivery:["push"]`, `inputSchema`, `payloadSchema`). `automation_create` description: `aether`
  events need no MCP server.
- Validation in `AutomationManager.validate`: for server `aether` call
  `AppEventCatalog.validate(event, args)` (known name, allowed keys, types, enums). Covers user,
  agent and plugin saves. `AutomationSpec.parseTrigger` stays generic.
- `EventWatchController.plan`: separate caps, MCP 8 (`MAX_WATCHES`, unchanged) and app 8
  (`MAX_APP_WATCHES`). App watches count toward `watchCount`, so they start
  `EventListenerService` when the setting is on; check its notification wording.
- `serverStates` in `AetherApp` filters out key `aether`. The app source ends a watch only for an
  unknown event or invalid arguments.

## 4. Delivery

- `AppEventBus`: `MutableSharedFlow` (replay 0, extra buffer 64, DROP_OLDEST), `tryEmit` only, plus
  a ring of the last 64 events. `epoch` = random 8 hex per process, `seq` = `AtomicLong`.
- `follow(spec, from)`: subscribe first; if `from.cursor` has the current epoch replay ring events
  with greater seq that match; go live skipping replayed seqs; drop ids in `from.seen`; emit
  `EventUpdate.Event(event, EventPosition("<epoch>:<seq>", seen + id))`; seq gaps or rate-limit
  drops add `data.missed = n` to the next delivered event. Foreign epoch: live only.
- At least once inside one process; positions saved by `EventWatchStore` after the action.
  User text: "App events are noticed only while Aether is running. Changes while it is closed or
  frozen are missed, and nothing is replayed after a restart."

## 5. Safety

- `AutomationSpec.describe` gives readable labels ("When a chat run finishes in Aether (project
  X)", "When the device starts charging"). Approval preview and sheet add: "Built-in Aether event.
  Its details (chat title, project, failure reason) reach the action as data, not instructions.";
  for `device.*` "Only noticed while Aether is running."; for `automation.finished` without
  `automationId` "Any automation.".
- Payload 4 KiB at source, then the existing 8 KiB fenced block, 3-block merge, 128 KiB Code Mode
  input. Permission cap unchanged (EVENT defaults to `CONFIRM_RISKY`).
- Plugins: `PluginAutomationSync.buildTask` rejects server `aether` unless the event starts with
  `device.`.

## 6. JVM tests

`AppEventCatalogTest`, `AppEventSourceTest` (filter, same-epoch replay, foreign epoch live only,
`seen` dedupe, gap and rate limit → `missed`, 4 KiB → `truncated`, depth cap, unknown event →
`Ended`), `CompositeEventSourceTest`, `DeviceTransitionsTest`, `RunEventsTest`, `AppEventLoopTest`;
extend `EventWatchControllerTest` (separate caps, `serviceWanted`), `PluginAutomationSyncTest`,
`AutomationToolsArgsTest`.

## 7. Work split

- Step 0 (done first): contract file and the two `appEvents` properties.
- Lane A (source and integration): `events/{AppEventBus, AppEventCatalog, AppEventSource,
  CompositeEventSource, DeviceEventMonitor}.kt`, `AetherApp.kt`, `EventWatchController.kt`,
  `AutomationManager.kt` (validate), `AutomationSpec.kt` (describe), `PluginAutomationSync.kt`,
  `AutomationTools.kt`, `McpEventsTool.kt`, `AutomationApprovalSheet.kt`, strings, this doc, tests.
- Lane B (emitters and loop rules): `events/RunEvents.kt`, `RunManager.kt`,
  `AutomationRunner.kt`, `AutomationEventDispatcher.kt`, `RunEventsTest`, `AppEventLoopTest`.

## Open risks

- Android 14+ cached-process queuing (device test with the listener service on and off).
- `automation.finished` for PROMPT actions means "started".
- Subagent follow-up runs can emit `run.finished` twice per turn.
