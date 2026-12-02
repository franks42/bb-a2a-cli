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
| T7   | differs| Neither stream nor blocking disconnect cancels: task runs to completion                       |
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

- **(a) Streaming, client killed after 5 s:** task stayed `working` and finished `completed`.
  **Contradicts the docs** ("server cancels the task").
  Likely cause (from reading `a2a_server.py` ~L920, not debugged): on disconnect it sets
  `task.cancel_flag` and then immediately `session.cancel_flag = None`, and the agent loop checks
  the session's flag.
- **(b) Blocking, client killed after 5 s:** task visible in `ListTasks` as `working` while
  running, finished `completed` ~21 s later.
  - Caveat: in the first attempt the same context was still busy with (a), and the new task was
    not visible in `ListTasks` while waiting on the per-context lock.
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
3. **Disconnect:** neither streaming nor blocking disconnect cancels (T7); both run to completion.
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
   - Caveat: T7a relies on what looks like a Swival bug. If it's fixed to match the docs, streaming
     must be owned by a daemon, but blocking (T7b) uses a separate code path.

## Implications for bb-a2a-cli

- Always run serve mode with `--no-history --no-memory`; put the allowlist in `swival.toml`.
- Keep the token and anything else private **outside** the base dir; allowlisted commands can read
  sibling dirs.
- Use `--sandbox nono` before trusting the agent with anything real.
- After any send, check `ListTasks` for the context: if it was non-empty before and the server has
  forgotten it, report "session lost (server restarted)" instead of carrying on silently.
- `cancel` should say "requested"; poll until the stream or task actually stops.
- Treat `failed` with a `max_turns` cap as resumable: offer `continue`.
- Keep polling under ~1 request/s per client to stay clear of the 60/min limit.

## Open questions

- Install `nono` and re-run T11 with `--sandbox nono --network provider-only --no-web-search`?
- Report the `--commands` serve-mode bug and the T7a disconnect behaviour upstream to Swival?
