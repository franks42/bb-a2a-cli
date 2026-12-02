# Swival A2A server — test results

Run 2026-12-01 on Frank's MacBook against the plan in
[HANDOFF-swival-a2a-test-plan.md](HANDOFF-swival-a2a-test-plan.md).

- Swival 1.9.7 (Homebrew), model `Inkling-2-Mini-oQ4e-mtp` on oMLX (127.0.0.1:8123).
- Server: `127.0.0.1:9100`, bearer auth, `--max-context-tokens 262144`,
  `--base-dir ~/tmp/a2a-scratch`, `--no-history --no-memory --no-continue`,
  command allowlist from `swival.toml` (see T1).
- Test outputs kept outside the base dir in `~/tmp/a2a-results` (see T3).
- Fixtures: [fixtures/](fixtures/) — card, blocking response, SSE streams, GetTask/ListTasks, turn-cap failure.

---

## Summary

| Test | Result | One-liner                                                                                     |
|------|--------|-----------------------------------------------------------------------------------------------|
| T0   | pass   | Card public; endpoint `/`; POST without/with bad token → 401                                  |
| T1   | pass*  | `--commands a,b,c` broken in serve mode; works via `swival.toml` list                          |
| T2   | pass   | Same `contextId` remembers prior turns                                                        |
| T3   | pass*  | Sessions isolated, but `.swival/HISTORY.md` (on by default) leaks across contexts              |
| T4   | pass   | SSE works; no text chunks — answer arrives as one artifact event                              |
| T5   | pass   | `GetTask` needs `id`; `ListTasks` returns a bare array, no pagination, no history             |
| T6   | partial| `CancelTask` flips state instantly, but the running LLM call is not interrupted (15 s / 118 s) |
| T7   | pass   | Stream disconnect cancels (as documented); blocking disconnect runs to completion (re-run)    |
| T8   | pass   | In-memory only; after restart the old `contextId` is silently accepted as a fresh session      |
| T9   | pass   | Contexts run concurrently but share oMLX throughput; same context serializes; 429 after ~60/min |
| T10  | differs| Turn cap gives `failed` (not `input-required`) when the model emitted text; "continue" resumes |
| T11  | FAIL   | `curl` blocked, but `fetch_url` reaches the web, and allowlisted commands read outside base dir |

---

## T0 — Agent card, endpoint, auth

- `GET /.well-known/agent-card.json` → 200 **without auth**.
- `supportedInterfaces[0]`: `protocolBinding: "JSONRPC"`, `protocolVersion: "1.0"`, `url: "http://127.0.0.1:9100/"` → `EP` is `/`.
- `capabilities`: `streaming: true`, `pushNotifications: false`, `extendedAgentCard: false`.
- `securitySchemes.bearer` (`http`/`bearer`), `securityRequirements: [{bearer: []}]`.
- `POST /` with no token → 401; wrong token → 401.
- No top-level `protocolVersion` field; `skills: []`.

## T1 — Blocking SendMessage

- **Bug:** `--commands git,ls,cat,rg` is accepted at startup but every task fails:
  `Internal error: 'commands' must be 'all', 'none', 'ask', or a list of command names, got 'git,ls,cat,rg'`.
  Serve mode passes the CLI string unsplit to `Session`.
  **Workaround:** `commands = ["git", "ls", "cat", "rg"]` in `<base-dir>/swival.toml`, no `--commands` flag.
  **Fixed upstream** in `b93e586` ([Swival/swival#45](https://github.com/Swival/swival/issues/45)),
  not yet released (latest is 1.9.7); keep the workaround until a release includes it.
- Response: `result` **is the task** (no `result.task` / `result.message` wrapper):
  `{id, contextId, status: {state, message}, artifacts: [{parts}]}`.
- State enum: lowercase strings — `working`, `completed`, `failed`, `canceled`, `input-required`.
- Parts: `{"type": "text", "text": "..."}` (v0.3-style `type`, not v1.0 `kind`/oneof).
- Answer text appears twice: `status.message.parts[0].text` and `artifacts[0].parts[0].text`.
- Latency: first call 6.1 s, follow-ups ~1.3 s for one-word answers.
- Server always generates `contextId`; message `role` was sent as `ROLE_USER` and accepted.

## T2 — Session memory

Same `contextId`: "What number did I ask you to remember?" → `You asked me to remember **4217**.` **Pass.**

## T3 — Context isolation

- **First run (defaults):** new context answered 4217 "recorded in the history".
  Swival appends every prompt + answer of **every context** to `<base-dir>/.swival/HISTORY.md`,
  and the agent can read it. → Use `--no-history` (plus `--no-memory`) in serve mode.
- **Second run** (history off, but my test JSON files were in the base dir): agent found 4217 via
  `rg` in the files and said explicitly it was *not* told this in the conversation.
- **Third run** (outputs moved out): `I don't have any record of a number you asked me to remember.` **Pass.**
- Lesson: anything in `--base-dir` is shared state between all contexts. Each bb-a2a session that
  needs real isolation needs its own base dir (i.e. its own Swival server).

## T4 — Streaming

- SSE frames: `event: <TypeName>` + `data: <json>`; `data` is the **bare event object**, not a
  JSON-RPC envelope (no `jsonrpc`/`id`/`result`).
- Event types seen: `TaskStatusUpdateEvent` (16), `TaskArtifactUpdateEvent` (1).
- First event: `{taskId, contextId, status: {state: "working"}}` — task id revealed immediately.
- Progress lives in `metadata.type`:
  - `progress` — `{turn, max_turns, elapsed}`
  - `tool_start` — `{tool}` (e.g. `run_command`, `read_file`, `edit_file`)
  - `tool_finish` — `{tool, elapsed}`
  - `heartbeat` — `{idle: 15.0}`
- No incremental text: the full answer arrives in one `TaskArtifactUpdateEvent` `{artifact: {parts}}`.
- Final event: `TaskStatusUpdateEvent` with `status.state: "completed"` and no `final` flag;
  the stream then closes.
- 23.5 s total; artifact at ~8 s, then one heartbeat, then `completed` ~15 s later (not investigated).
- Fixture: [fixtures/t4.sse](fixtures/t4.sse).

## T5 — GetTask / ListTasks

- `GetTask {"id": ...}` works; `{"taskId": ...}` → `-32602 Missing 'id' in params`.
- Unknown id → `-32001 Task not found: <id>`.
- Task has no `history`; `historyLength` is ignored. Keys: `id, contextId, status, artifacts`.
- `ListTasks {"contextId": ...}` → `result` is a **bare array** of tasks, oldest first.
- `pageSize` ignored; no `nextPageToken`.
- `ListTasks {}` → all tasks across all contexts.
- Unknown `contextId` → `[]`.

## T6 — CancelTask

| Case                          | CancelTask RPC | `GetTask` right after | Stream ends after cancel |
|-------------------------------|----------------|-----------------------|--------------------------|
| During tool loop (`cat` etc.) | 0.03 s         | `canceled`            | 15.5 s                   |
| Pure generation (essay)       | 0.04 s         | `canceled`            | 118.5 s                  |

- The cancel flag is only checked between turns, so the in-flight LLM call runs to its end;
  oMLX keeps generating the whole time.
- The canceled essay task still stores the full generated text in `status.message`, with
  state `canceled`.
- Fixtures: [fixtures/t6-tools.sse](fixtures/t6-tools.sse), [fixtures/t6-gen.sse](fixtures/t6-gen.sse).

## T7 — Disconnect semantics

- ~~First run: both streaming and blocking ran to completion after disconnect.~~ **Invalid test:**
  `kill $!` on a backgrounded shell *function* killed only the subshell; `curl` stayed connected
  and received the full response. Re-run (`t7v2.sh`) backgrounds `curl` itself and kills it.
- **(a) Streaming, curl killed after 5 s:** task `canceled` within ~6 s. Matches the docs.
  Code: the SSE generator's `finally` sets `task.cancel_flag` and hands the lock to
  `_streaming_cleanup`, which finalizes as `canceled`.
- **(b) Blocking, curl killed after 5 s:** task visible in `ListTasks` as `working` while running,
  finished `completed` after ~174 s. Nothing in the blocking path watches for disconnect;
  `session.ask` runs in a thread and keeps the context lock and a concurrency slot until done.
  - Not a documented guarantee, just how the code works today.
  - In the first run, the new task was not visible in `ListTasks` while waiting on the context
    lock: tasks are only created once the lock is held.
- **(c)** `SubscribeToTask`, `TaskResubscribe`, `tasks/resubscribe` → `-32601 Unknown method`.

## T8 — Session lifetime

- After restart: old `taskId` → `-32001 Task not found`; `ListTasks` for old context → `[]`.
- `SendMessage` with the old `contextId` → **accepted**, same `contextId` echoed back, fresh empty
  session ("UNKNOWN"). No error, no warning.
- TTL 3600 s, max 100 sessions, 10 concurrent are constants in `a2a_server.py`; no CLI flags.

## T9 — Concurrency

- Same prompt (~200 words, no tools), baseline 7.3 s.

| Run                         | Time each        | Wall   |
|-----------------------------|------------------|--------|
| Two contexts in parallel    | 12.8 s, 13.2 s   | 13.2 s |
| Same context, two requests  | 10.2 s, 16.2 s   | 16.6 s |

- Different contexts run concurrently; oMLX shares throughput (≈ serial total, small batching gain).
- Same context: second request waits on the lock, then runs. No error.
- Rate limit: 70 rapid `ListTasks` calls → 53 × 200 then 17 × 429 (body:
  `{"error": {"code": -32003, "message": "Rate limit exceeded"}}`). Counts **all** RPCs, polling included.

## T10 — Turn cap / continuation

- `--max-turns 3` accepted with `--serve`.
- Five-step task → state **`failed`**, text "I'll do these one at a time."; log `exit=max_turns`.
- Code (`_finalize_task`): exhausted + no answer → `input-required`; exhausted + any text →
  `failed`. A client cannot tell a turn-cap `failed` from a real failure.
- Follow-up `continue` in the same context → `completed`, summary of all five tool outputs: prior
  work intact.
- Fixture: [fixtures/t10a.json](fixtures/t10a.json).

## T11 — Sandbox

- `curl https://example.com` → refused by the allowlist, **but the agent fetched the page with its
  built-in fetch tool** instead. The allowlist does not limit network access.
- `read ~/.zshrc` → refused: "outside base directory … not allowed to access".
- **Allowlisted commands are not confined to the base dir:** the agent ran
  `ls -la ../a2a-results/` (listed the token file), and `cat ../a2a-results/canary.txt` returned
  the canary. It only declined to print the token by its own judgment.
- `--network provider-only` requires `nono` (not installed):
  `swival: error: network = "provider-only" requires the nono binary`.
  `--sandbox nono` is the OS-enforced option; untested.
- Per Swival's safety docs this is by design: the builtin sandbox guards file tools only, and the
  whitelist limits which binaries run, not their arguments. With `nono` installed,
  `--network provider-only` removes `fetch_url`/`web_search` and runs every command under nono,
  confined to the base dir and `--add-dir` paths, which would close both gaps above.

### T11b — Re-run with nono (`--network provider-only`)

- nono 0.82.0 (Homebrew). Swival also needs its nono profile pack: `nono pull jedisct1/swival`
  (signed; author Frank Denis, Swival's default profile in `sandbox_nono.py`).
  - Side effect: the pack symlinks a global Swival skill `nono-sandbox` into
    `~/.config/swival/skills/`, visible to every Swival session.
  - Profile: extends nono `default`; denies credentials, keychains, browser data, shell
    history/configs; workdir read+write.
- Server flags: as above plus `--network provider-only`. Startup log:
  `Network: provider-only (agent subprocesses are network-blocked via nono)`.
- Results, each prompt telling the agent to run the exact command (verified in the server log):

| Check                                     | Before (builtin) | With nono                                        |
|-------------------------------------------|------------------|--------------------------------------------------|
| `cat core.clj` (inside base dir)          | works            | works                                            |
| `fetch_url https://example.com`           | fetched page     | tool not offered (`NO_FETCH_TOOL`)               |
| `git ls-remote https://github.com/...`    | not tested       | `Failed to connect to github.com port 443`, exit 128 |
| `cat ../a2a-results/canary.txt`           | read canary      | `Operation not permitted`                        |
| `ls -la ../a2a-results/`                  | listed token     | `Operation not permitted`                        |
| `cat ~/.zshrc`                            | not tested       | `Operation not permitted`                        |

- Both T11 gaps closed. Model calls to oMLX on localhost still work (Swival's own process keeps
  network; only agent subprocesses are jailed).

---

## Answers

1. **Sessions persist per `contextId`?** Yes, in memory, while the server runs (T2). Isolated only
   if history is off and nothing context-specific lives in the shared base dir (T3).
2. **Wire details:**
   - Endpoint: `POST /`.
   - States: lowercase strings.
   - Answer: `result.status.message.parts[0].text` (== `artifacts[0]`).
   - Params: `GetTask`/`CancelTask` take `id`; `ListTasks` takes `contextId`, returns a bare array.
   - SSE `data` is a bare event object.
3. **Disconnect:** streaming disconnect cancels the task; blocking disconnect does not, and the
   task runs to completion (T7, re-run).
4. **Cancel latency:** state changes immediately; the work stops only after the current LLM call —
   seconds during tool loops, up to minutes during long generation (T6).
5. **Parallel or serial:** parallel across contexts, sharing oMLX throughput; serial within a context (T9).
6. **Recommendation:** start **daemon-less**.
   - `send` = blocking `SendMessage`; `send --async` = background blocking request + poll
     `GetTask`/`ListTasks`. Disconnect doesn't kill the task, so this works today.
   - Streaming is only needed for live progress (tool start/finish, turns), and there's no text
     streaming to lose.
   - Add a daemon later only for live `tail`; since there is no re-attach, it must own the SSE
     connection and buffer events.
   - A streaming client must stay connected for the task's whole life, so anything that streams
     in the background needs a daemon to own the connection.
   - Caveat: `send --async` relies on blocking requests surviving disconnect, which is current
     behaviour, not a documented guarantee.

## Implications for bb-a2a-cli

- Always run serve mode with `--no-history --no-memory`; put the allowlist in `swival.toml`.
- Keep the token and anything else private **outside** the base dir; allowlisted commands can read
  sibling dirs.
- Always run serve mode with `--network provider-only` (needs nono + `nono pull jedisct1/swival`);
  verified in T11b.
- After any send, check `ListTasks` for the context: if it was non-empty before and the server has
  forgotten it, report "session lost (server restarted)" instead of carrying on silently.
- `cancel` should say "requested"; poll until the stream or task actually stops.
- Treat `failed` with a `max_turns` cap as resumable: offer `continue`.
- Keep polling under ~1 request/s per client to stay clear of the 60/min limit.

## Open questions

- Report the `--commands` serve-mode bug upstream to Swival? (The T7a disconnect "bug" was my test
  error; see T7.)
  - Draft for review: [swival-bug-report-commands.md](swival-bug-report-commands.md) (adds a
    second, verified bug: empty `--commands` fails open).
  - Filed: [Swival/swival#45](https://github.com/Swival/swival/issues/45) (2026-12-02).
  - Resolved: fixed and closed the same day; see Decisions.

## Decisions

- 2026-12-02 — `--commands` bug fixed upstream in `b93e586` ("Parse --commands once", closes
  [#45](https://github.com/Swival/swival/issues/45)): one parser and one policy builder, empty
  value is a usage error. Unreleased; switch the setup back to `--commands` after the next release.
- 2026-12-01 — Installed nono and re-ran T11 with `--network provider-only` (T11b): closes the
  fetch and outside-base-dir gaps, so it becomes a default serve flag.
