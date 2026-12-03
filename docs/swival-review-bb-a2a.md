# Swival review of bb-a2a-cli

2026-12-02 · commit `087823d` (`git log -1 --oneline`)

Scope: read-only review of the bb-a2a-cli project (README.md, docs/DESIGN.md, docs/RESULTS.md, src/bb_a2a_cli/*.clj, test/bb_a2a_cli/*.clj, test/fake/swival.clj). No code was changed or run. Only problems that can be pointed to in the code are reported; anything uncertain is marked "not sure".

## Summary

- The design is sound and the code follows it closely: one `swival --serve` per work dir, found from cwd, sessions keyed by dir, token in a 0600 file outside the base dir, `--network provider-only`, session-lost detection before send.
- The weakest links are the ones the design leaves to the user and the CLI never checks: the `swival.toml` allowlist is never verified, `--serve-auth-token` is passed on the command line (visible in `ps`, documented as a known limit), and `a2a start` never looks at the base dir it is about to sandbox.
- Session records are read-modify-write with no lock, so concurrent `a2a` calls lose records; the server records have the same race but are rarer.
- `stop!` deletes the token file and drops the record even when the process was NOT killed (pid recycled / command-line guard failed) — the server is left running, untracked and unauthenticated.
- The CLI's error handling is brittle at the edges: unknown options and malformed config files crash with a stack trace instead of a clean exit 1, and `tasks`/`task`/`cancel` do not run the session-lost check `send` does.
- Docs drift: `sessions.clj` says sessions are keyed by URL (they are keyed by dir for managed servers), DESIGN says `max-context-tokens` is overridable by flags (there is no such flag), and the isolation recipe is marked "put in README" but is not in the README.

## Findings

### 1. High — `a2a start` never checks that the allowlist actually exists

- Location: `src/bb_a2a_cli/servers.clj:131-191` (`start!`), `src/bb_a2a_cli/servers.clj:106-117` (`swival-command`)
- What is wrong: The design (DESIGN.md:101, RESULTS.md:232) and the test plan both put the command allowlist in `<base-dir>/swival.toml` (`commands = [...]`), because `--commands` is broken in serve mode in Swival 1.9.7. `swival-command` never reads, checks or writes `swival.toml`, and `start!` does not warn when the base dir has none. With no allowlist, the agent runs with Swival's default command policy — not something `a2a` can verify or refuse.
- Failing scenario: `a2a start ~/work/myproj` in a fresh directory. Swival starts with no `swival.toml`; the agent is free to run whatever binaries it can reach (subject to nono's file/network confinement), and nothing in the CLI tells the user the allowlist is absent. The nono sandbox still confines file access and the network, so this is not a full escape — but the allowlist is Swival's own policy and it is silently absent.
- Suggested fix: in `start!`, check for `<dir>/swival.toml`; if it is missing (or has no `commands` list), either refuse with a clear message or write a minimal allowlist and say so. At minimum, print a warning in the `start` output. Do not silently launch.

### 2. High — concurrent `a2a` calls lose session records

- Location: `src/bb_a2a_cli/sessions.clj:54-56` (`update!`), used by `cmd-send` via `remember!` (`src/bb_a2a_cli/main.clj:208-211`) and by `cmd-forget`
- What is wrong: `update!` does load → mutate → save with no lock or compare-and-swap. Two `a2a` processes that load the same file and then save each overwrite each other.
- Failing scenario: `a2a send -s demo "hi"` and `a2a send -s demo2 "hi"` run concurrently (the README's whole mental model is parallel contexts). Both load the same file, both save — one session's record is silently lost. The lost record means the next `send -s demo2` starts a fresh context and the server-side session (with its full prior history) is never used — or, if the record is lost before the server is restarted, the session-lost check is skipped.
- Suggested fix: take a short-lived lock file in the state dir (e.g. a `.lock` with atomic create-or-wait), or make the update atomic with an in-process flock/`FileLock`, or key records per-session in separate files. Even a best-effort retry around the load/save would shrink the window.

### 3. High — `stop!` deletes the token file and drops the record even when the process was NOT killed

- Location: `src/bb_a2a_cli/servers.clj:203-219`
- What is wrong: In every branch of `stop!` — including the `"pid now belongs to another process; not killed"` branch — it unconditionally deletes the token file and removes the record from `servers.edn`.
- Failing scenario: the pid recorded in the server record was recycled (or `swival-pid?` false-negatives, see finding 4). The outcome line says "not killed", but the token file is deleted and the record is gone. `a2a ls` then shows nothing, `a2a send` falls back to the default URL (`http://127.0.0.1:9100`), and the real server — if still running — is left untracked and unauthenticated. The user has no way to stop it or reconnect.
- Suggested fix: only delete the token file and remove the record when the process was actually stopped (or when it is confirmed dead). On a failed/refused kill, leave the record and the token file in place and report that the server is still running.

### 4. Medium — `swival-pid?` trusts an unidentifiable pid

- Location: `src/bb_a2a_cli/servers.clj:193-201`
- What is wrong: When `ProcessHandle.info.commandLine` is unavailable (`cmd` is nil), the guard returns true — it is supposed to "trust the port being ours" but performs no port check at all. Combined with finding 3, a recycled pid could be treated as ours and destroyed.
- Failing scenario: the recorded pid gets recycled by the OS while the original swival died, and `commandLine` is unavailable on the platform (or the handle is only weakly available). `stop!` then calls `.destroy` on an innocent process.
- Suggested fix: when the command line is unavailable, either refuse to kill (and report "unknown process") or verify the port is actually owned by the pid before destroying it. Do not trust an unidentifiable handle.

### 5. Medium — token is passed on the command line, visible in `ps`

- Location: `src/bb_a2a_cli/servers.clj:112`
- What is wrong: `--serve-auth-token <token>` is on the command line, so any local user can read the token from `ps` (RESULTS.md:101-102, DESIGN.md:101-102 document this as a known limit, and suggest an upstream request for an env var or file).
- Failing scenario: on a shared machine, another user runs `ps -eo pid,args | grep swival` and gets the bearer token for every started server. With the default allowlist, the agent's commands are confined, but the token itself grants full A2A access to the server (T1: anyone with the bearer token + ids can resume/cancel).
- Suggested fix: keep the known limit, but surface it in `a2a start` output ("token visible in ps — shared machine?"), and file/track the upstream env-var/file request. Do not silently downgrade the control.

### 6. Medium — `tasks`/`task`/`cancel` do not run the session-lost check

- Location: `src/bb_a2a_cli/main.clj:247-273` (`cmd-tasks`, `cmd-task`, `cmd-cancel`), vs. `src/bb_a2a_cli/main.clj:188-197` (`check-session-alive!`, called only from `cmd-send`)
- What is wrong: `send` refuses to carry on a session whose server forgot it (exit 3); `tasks`, `task` and `cancel` have no such check. A server restart is silently invisible — `tasks` prints an empty list and exits 0.
- Failing scenario: the server restarts; `a2a tasks -s demo` prints nothing and exits 0. The user concludes the session is empty (or the context is intact). Worse, `task <id>` after a restart hits `-32001 Task not found` — which at least errors, but `tasks` is a silent lie.
- Suggested fix: run the same session-lost check (or at least an empty-list warning) for `tasks`, and treat `-32001` consistently across `task`/`cancel`.

### 7. Medium — error handling is brittle at the edges

- Location: `src/bb_a2a_cli/main.clj:348-367` (`run`), `src/bb_a2a_cli/main.clj:64-78` (`parse-args`), `src/bb_a2a_cli/servers.clj:51-53` (`load-config`)
- What is wrong: `run` catches only `ExceptionInfo`. `cli/parse-args` raises a plain `IllegalArgumentException` on unknown options (likely, not verified), and `edn/read-string` on a malformed `config.edn` or `sessions.edn`/`servers.edn` raises a plain exception. These propagate out of `run` and produce a stack trace and a non-graceful exit.
- Failing scenario: `a2a send --bogus "hello"` — expected: a clean `a2a: unknown option` exit 1. Instead (unverified): an unhandled exception with a stack trace. Same for a hand-edited `~/.config/bb-a2a/config.edn` with a typo — the CLI crashes instead of reporting the config error.
- Suggested fix: catch `Exception` in `run` (or wrap the parse/config steps), emit a clean one-line error, and exit 1. Keep the EDN error shape.

### 8. Medium — `a2a start` argument misparse for `--`

- Location: `src/bb_a2a_cli/main.clj:305-313`
- What is wrong: everything after `--` is treated as Swival args, so `a2a start -- /work/proj` (a plausible way to ask for a directory) starts Swival in the current directory with `/work/proj` as a bogus Swival argument.
- Failing scenario: `a2a start -- /work/proj` — expected: start in `/work/proj`. Actual: Swival starts in cwd with `/work/proj` passed to it as an argument, which Swival rejects or misinterprets.
- Suggested fix: reject a DIR after `--` with a usage error, or treat a single non-flag argument after `--` as the DIR. At minimum, document that DIR comes before `--`.

### 9. Low — `start!` orphans old token files and logs on re-start

- Location: `src/bb_a2a_cli/servers.clj:152-191`
- What is wrong: when a dead server is re-started, the new record is written but the old token file (and log) are never deleted. The old file is never referenced by any record, but it is never cleaned up either.
- Failing scenario: start → stop-ish (server dies) → start again. The tokens directory accumulates an orphaned file per restart. On a long-lived work machine this grows unboundedly.
- Suggested fix: delete the old token file and old log when replacing a record (or refuse to overwrite a stale record and tell the user to `stop` first).

### 10. Low — `free-port` TOCTOU

- Location: `src/bb_a2a_cli/servers.clj:87-89`
- What is wrong: the port is chosen by opening and closing a `ServerSocket`, then released before Swival binds it. A process can grab the port in between.
- Failing scenario: two `a2a start` calls for different dirs in the same second race for the same free port; the second one fails to bind and exits with a confusing log-tail error.
- Suggested fix: bind the socket for the duration of the start (or let Swival bind port 0 and read the actual port from its log). At least surface the "port taken" case clearly.

### 11. Low — nil provider/base-url in config produces a raw crash

- Location: `src/bb_a2a_cli/servers.clj:106-117`, `src/bb_a2a_cli/servers.clj:151-149`
- What is wrong: `start!` only checks that `:model` is present. `"--provider" provider` / `"--base-url" base-url` are interpolated unconditionally, so a config with `:provider nil` or `:base-url nil` puts a `nil` in the argv and `ProcessBuilder` throws a `NullPointerException`.
- Failing scenario: `~/.config/bb-a2a/config.edn` contains `{:model "m" :provider nil}`. `a2a start` crashes with an NPE instead of a clean message.
- Suggested fix: validate `:provider` and `:base-url` in `start!` the same way `:model` is validated (or treat nil as "omit the flag").

### 12. Low — `unsafe-dir?` creates the state dir as a side effect

- Location: `src/bb_a2a_cli/servers.clj:119-125`
- What is wrong: the "is this directory safe?" check writes to disk (`fs/create-dirs`) to compute the canonical state dir. The function is meant to be a predicate.
- Failing scenario: not a crash, but a read-only/failing filesystem can make the check fail in an unexpected place.
- Suggested fix: canonicalize the state dir path without creating it (or create it only in the code path that actually needs it, `start!`).

### 13. Low — `accumulate` treats `:artifacts` and `:artifact` inconsistently

- Location: `src/bb_a2a_cli/client.clj:181-194`
- What is wrong: `:artifact` (singular) appends to `:artifact-text`; `:artifacts` (plural, the non-Swival shape) **replaces** `:artifact-text`, discarding anything accumulated from singular events. The two shapes are not reconciled.
- Failing scenario: a stream that emits one `artifact` event then one `artifacts` event (a non-Swival server) loses the first artifact's text.
- Suggested fix: append for both shapes, or always concatenate all artifacts in order.

### 14. Low — docs drift

- Location: `src/bb_a2a_cli/sessions.clj:1-5`, `docs/DESIGN.md:103-104`, `docs/DESIGN.md:117-125`, `README.md`
- What is wrong: three mismatches. (a) `sessions.clj`'s docstring says sessions are "keyed by server URL", but `resolve-server` keys managed servers by their dir — the docstring lies about the storage scheme. (b) DESIGN says model settings are "overridable by flags", but `cmd-start` (`src/bb_a2a_cli/main.clj:310-311`) selects only `:model :base-url :provider :network` — there is no `--max-context-tokens` flag, so it is config-file-only. (c) DESIGN marks the isolation recipe "(put in README)" but the README has no recipe — the recipe is currently only in the design doc.
- Failing scenario: a user reading the code or the README gets a different picture than the design doc. (c) is the concrete gap: an agent orchestrating `a2a start` for a work directory has nothing to follow in the README.
- Suggested fix: fix the docstring, add `--max-context-tokens` (or document the config-only path), and add the recipe to the README.

### 15. Low — `stop!` kills only the parent process

- Location: `src/bb_a2a_cli/servers.clj:203-219`
- What is wrong: `.destroy h` kills the swival process; any agent commands running under nono (grandchildren) are not killed. After the 10 s grace period the parent is force-killed, but the grandchildren are left to their own devices.
- Failing scenario: an agent is mid-task when `a2a stop` runs; the parent dies but a nono-wrapped command (e.g. `git`) keeps running.
- Suggested fix: kill the process group/tree, or document that in-flight agent commands are not guaranteed to stop.

### 16. Low — `progress-printer` prints `turn N/nil` and can crash on non-map events

- Location: `src/bb_a2a_cli/main.clj:167-179`, `src/bb_a2a_cli/client.clj:133-163`
- What is wrong: if an SSE event has metadata without `max_turns`, the line reads `· turn 1/nil`. And if a data line is not parseable JSON, the event is the raw string; `(:metadata ev)` / `(:contextId ev)` on a string is unverified — if `get` on a string throws (as Clojure's `get` is documented to do), the streaming path crashes. The fixture test never passes a raw string event to `accumulate` or the printer, so this is unverified.
- Failing scenario: a non-Swival server emits an event whose data is not JSON; `a2a send --stream` crashes on the progress printer or the early `remember!`.
- Suggested fix: handle a string event in the printer/accumulate (treat it as a no-op), and use `max_turns` with a fallback.

### 17. Low — `unsafe-dir?` refuses `$HOME` by absolute path only

- Location: `src/bb_a2a_cli/servers.clj:119-125`
- What is wrong: the home check compares the canonical `dir` to the canonical home. A directory that is the home's *ancestor* (e.g. `/Users`) is not refused, though it is as broad. Not a real risk on macOS/Linux but the check is narrower than the intent.
- Failing scenario: `a2a start /Users` — allowed, and every agent task could read everything under `/Users` except what nono confines... actually nono confines file access to the base dir, so the agent can still read only `/Users`. The real issue is the sandbox boundary is as broad as the chosen dir.
- Suggested fix: refuse any dir that is a parent of (or equal to) home or `/` — or at least warn.

## Corner cases to guard

- **Concurrent `a2a` calls**: two `send`s at once (finding 2); a `send` racing `stop` for the same dir; a `send` racing `start` for the same dir (two servers could be launched for the same dir — `start!` re-checks `existing` but not atomically; the second `start` could overwrite the first's record and leave two servers running).
- **Server crash or restart**: `send` catches it via the session-lost check, but `tasks`/`task`/`cancel` do not (finding 6); a dead server leaves a stale record — `start!` overwrites it but leaves the old token file and log behind (finding 9).
- **Port reuse**: `free-port` is TOCTOU (finding 10); a recycled port could also make `swival-pid?` accept a different process (finding 4).
- **Stale records**: `stop!` leaves an orphaned record when the process died between `status` and `stop!` — handled, but the token file is deleted even when the process was not ours (finding 3). `ls` should show "dead" — it does.
- **Very long or non-UTF-8 output**: the answer text is printed with `println` (stdout encoding) and `--edn` with `pp/pprint`; a non-UTF-8 byte sequence in an artifact is passed through unexamined. Not verified — should be tested.
- **Rate limits**: `send` uses at most two RPCs (ListTasks + SendMessage) and `ls` does one card check per server; a tight loop of `ls` on many servers could trip the 60/min limit. Worth a backoff note, not a fix.
- **Timeouts**: the blocking `send` timeout (default 900 s) does not kill the task; the message says so, good. But `--timeout` applies to the whole request — for `--stream` it may or may not apply per-read (unverified). A hung stream with no events could hang the CLI indefinitely.
- **Ctrl-C**: during `send --stream`, the task is canceled server-side (T7a), but the CLI does not catch the interrupt and does not print "task canceled" — the user sees an unhandled exception. During blocking `send`, Ctrl-C interrupts the HTTP request, and the task keeps running server-side — the CLI does not say so.
- **Odd directory names**: names with spaces, `~`, or non-ASCII — `slug` sanitizes the file-name for the token/log path (good), but the dir itself is used as a record key (fine, EDN). `canonical` should handle symlinks and `..`. Worth a test.
- **Missing nono/swival/model**: `start!` fails clearly when the binary is missing (IOException → "can't run swival"), but if `nono` is absent, Swival refuses to start with `--network provider-only` (T11b) and the CLI reports the log tail — the log tail may include the token if Swival logs its argv (unverified). Worth a test. Missing model: clean error (good).
- **A2A responses that differ from Swival's**: `card-endpoint` takes the first JSONRPC interface (good); `list-tasks` accepts a bare array or `{:tasks [...]}` (good); the SSE parser handles the spec-wrapped shape (good); but `accumulate`/`stream-summary` assume `artifact`/`status.message` shapes (finding 13), and `task-summary` assumes the blocking `result` is the task (fine for Swival, possibly wrong for other servers — unverified).
- **`--new` racing another `--new`**: two fresh contexts for the same session name — the later record wins; the earlier context is orphaned server-side (fine, TTL) but the session record silently forgets it.
- **`a2a stop` when the server was started by a different user/UID**: no check that the pid is ours; `swival-pid?` partially covers it (findings 3/4).
- **State-dir corruption**: `sessions.edn` / `servers.edn` are EDN — a hand edit or a truncated file makes `edn/read-string` throw, which (finding 7) crashes the CLI.

## Swival calling Swival over A2A

Short answer: it is possible in principle, but it is not something the current design supports out of the box, and I would not make it the default path.

What the agent would need to run `a2a send --url http://127.0.0.1:PORT --token-file <path> "..."` from inside its sandbox:

1. **Allowlist.** The agent may only run commands in `swival.toml`'s `commands` list. `a2a` (and `bb`, if `a2a` is a wrapper script) would have to be added. This is a deliberate policy change, not a default.
2. **Network.** With `--network provider-only`, the agent's subprocesses are confined to the provider endpoint (oMLX on localhost). A call to another Swival on a different localhost port is not obviously allowed — nono's exact semantics for non-provider localhost connections are unverified, but the safe reading is that it is blocked. Allowing it means a custom nono profile or a weaker network policy, which reopens the T11b gaps.
3. **Token.** The token file lives in the state dir (outside the base dir) and nono denies the agent's read. The clean options are: an `A2A_TOKEN` environment variable (inheritance through nono is unverified), or `--add-dir` with a read-only directory containing exactly one token file (nono's `--add-dir` grants read+write by default; a dedicated read-only mount is unverified). Both are security-sensitive: the agent would hold a bearer token for another server.
4. **State dir.** `a2a` reads `~/.local/state/bb-a2a/sessions.edn` and the server records; the agent cannot read the state dir, so `a2a send` inside the agent fails before the network call. The workaround is `--url` + `--token-file` and `--new`, but the CLI still touches the state file (e.g. `sessions/load-all`), which is unverified against the confinement.

Nested `a2a start` from inside the agent is not viable: the inner Swival's base dir would be inside the outer sandbox (fine in principle), but the inner `a2a` would again touch the state dir (blocked), the inner Swival would need its own nono profile (nested nono is unverified), and the design explicitly assigns isolation to the orchestrator, not to `a2a`. Do not build this.

Is it a good idea? For **testing**, yes — as a deliberately unsandboxed (or carefully allow-listed) scenario, one agent calling another via `a2a` is a legitimate end-to-end test of the CLI and the A2A wire shape. But do it from the **orchestrator** (the outer agent, which owns the state dir and the tokens), not from inside the agent: the orchestrator starts both servers with `a2a` and sends between them. That exercises the real CLI against the real sandbox without putting a bearer token in the agent's reach. For production, agent-to-agent calls with a bearer token inside a sandboxed agent are a poor boundary: the token is a full-access credential (T1) and the agent is the least trustworthy party in the loop.

## Test gaps

- No test for concurrent `a2a` calls (two sends at once, or send racing start/stop) — the session-record race (finding 2) is untested.
- No test for `stop!` when the recorded pid was recycled or the command-line guard fails — the "not killed" path deletes the token file and drops the record (findings 3/4) and is untested.
- No test for `tasks`/`task`/`cancel` after a server restart (the missing session-lost check, finding 6).
- No test for `send` timeout behavior (the task keeps running; the message; exit 1) — the timeout path in `cmd-send` is untested.
- No test for `a2a ls` with a dead server (status `dead`).
- No test for `a2a start` with no `swival.toml` in the base dir (finding 1), or for a missing model (the clean error).
- No test for `send --stream` Ctrl-C / interrupt handling.
- No test for the token file's permissions (0600) or for the token never appearing in logs/output.
- No test for `forget` or `sessions` (both are simple but untested).
- No test for `card` (only via `connect` indirectly).
- No test for `a2a stop` via cwd (only `--dir` is tested).
- No test for `--max-context-tokens` in the config file (the flag does not exist; the config path is untested).
- No test for non-UTF-8 / very long answer text.
- No test for the `--url` + `--token-file` path combined with a recorded dir (the two session keys).

## Open questions

- Does Swival 1.9.7 re-read `swival.toml` per task, or only at startup? If per task, the allowlist is agent-writable (the base dir is agent-writable) — that would be a real hole worth raising. Not sure.
- What is nono's exact network policy for non-provider localhost ports (does `provider-only` block `127.0.0.1:9101`)? Not sure; only localhost-oMLX and github.com:443 were tested.
- Does `--add-dir` support read-only mounts? Not sure.
- Is `ProcessHandle.info.commandLine` available on the target platforms (macOS/Linux)? The code has a fallback that is weaker than the comment claims; not sure how often it fires.
- Does `:timeout` in `babashka.http-client` apply to a whole streaming response or to each read? Unverified — a hung stream could hang the CLI.
- What is the A2A v1.0 spec's actual shape for streaming events (wrapped vs bare)? The code handles both but only Swival's bare shape is tested.
- Does Swival log its argv (or the token) at startup? If so, the log tail printed on a startup failure leaks the token. Unverified.
- Is the `a2a` command installed via bbin a wrapper script or a bb script? It matters for the allowlist question above. Not sure.

---

## Triage (Claude, 2026-12-02)

Checked against the code; fixed in the commit after `49e9cf7` unless noted.

| #  | Verdict                                                                          | Action                                               |
|----|----------------------------------------------------------------------------------|------------------------------------------------------|
| 1  | valid (Swival's default is all commands)                                         | `start` refuses it; `--allow-all-commands` overrides |
| 2  | valid; also a shared `.tmp` name made parallel writers crash                     | file lock around every update; test with 8 processes |
| 3  | valid                                                                            | record and token kept unless the server is gone      |
| 4  | valid                                                                            | unreadable command line → not killed                 |
| 5  | known limit                                                                      | unchanged; upstream request still open               |
| 6  | valid for `tasks`; `task`/`cancel` already error                                 | `tasks` exits 3 on a lost session                    |
| 7  | partly: unknown options were silently ignored, not a crash; bad EDN did crash    | unknown options are errors; one-line file errors     |
| 8  | valid                                                                            | DIR after `--` is a usage error                      |
| 9  | not valid: token and log paths are fixed per dir, so they're reused              | none                                                 |
| 10 | valid, rare                                                                      | none; a bind failure shows the log tail              |
| 11 | valid                                                                            | settings checked before launch                       |
| 12 | valid                                                                            | check no longer creates the state dir                |
| 13 | by design: `artifacts` is a full Task snapshot                                   | comment in `accumulate`                              |
| 14 | valid                                                                            | docstring, `--max-context-tokens`, recipe in README  |
| 15 | valid                                                                            | `stop` also kills leftover descendants               |
| 16 | partly: no crash (keyword lookup on a string is nil); `turn 1/nil` is real       | prints `turn 1` without a max                        |
| 17 | valid (confirmed with a state dir outside home)                                  | parents of `$HOME` refused                           |

Start racing start (corner cases): `start` now holds a per-dir lock.
