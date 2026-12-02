# Hand-off: Swival A2A server — curl test plan

**For:** Claude Code on Frank's MacBook (needs local oMLX + Swival)
**Goal:** Verify Swival's A2A server behaves well enough to build `bb-a2a-cli`
(bb daemon holding A2A sessions + bb scripts as an EDN-emitting CLI, same
pattern as bb-nrepl-cli). Record results in `docs/RESULTS.md`.

---

## What the docs already claim (swival.dev/pages/a2a.html, Dec 2026)

| Topic | Documented behaviour | Verify? |
|---|---|---|
| Protocol | A2A v1.0, **JSON-RPC binding only** (no REST) | T0 |
| Agent card | `/.well-known/agent-card.json`; declares streaming + bearer scheme | T0 |
| RPC endpoint path | **not documented** — read it from the agent card | T0 |
| Methods | `SendMessage` (blocking), `SendStreamingMessage` (SSE), `GetTask`, `ListTasks` (filter by `contextId`), `CancelTask` | T1–T6 |
| Not supported | `SubscribeToTask` (re-attach to a stream), push notifications | T7 |
| Sessions | one Session per `contextId`, state carries across messages; TTL 1 h; max 100, LRU eviction; busy sessions protected | T2, T8 |
| Concurrency | per-context sequential lock; global 10 concurrent; 60 req/min per client → HTTP 429; 1 MB body limit | T9 |
| Cancel | flag checked between tool calls and at turn start (not instant) | T6 |
| **Stream disconnect** | **server cancels the task** | T7 — critical |
| Task states | completed / input-required (turns exhausted, no answer) / failed / canceled | T10 |
| Security | `contextId`/`taskId` are handles, not credentials — anyone with the bearer token + id can resume/cancel | design note |
| Defaults | `--serve-host 0.0.0.0` (!), port 8080, no auth | always override |

---

## Setup

```bash
# 1. Scratch repo so the agent can't hurt anything real
mkdir -p ~/tmp/a2a-scratch && cd ~/tmp/a2a-scratch && git init -q
printf '(ns demo.core)\n(defn add [a b] (+ a b))\n' > core.clj && git add . && git commit -qm init

# 2. Model on oMLX (same settings as Frank's `swival ... --repl` sessions)
curl -s 127.0.0.1:8123/v1/models | jq -r '.data[].id'   # should list the id below
export MODEL=Inkling-2-Mini-oQ4e-mtp

# 3. Token + server (localhost only, auth on)
#    Everything that isn't the agent's workspace (token, helpers, logs, test
#    output) lives in ~/tmp/a2a-results, OUTSIDE the base dir: the agent
#    searches the base dir, and allowlisted commands can read sibling dirs too.
#    Token is in a 0600 file so a second terminal (T6, T9) can source it.
mkdir -p ~/tmp/a2a-results
export A2A_TOKEN=$(openssl rand -hex 24)
(umask 077; echo "export A2A_TOKEN=$A2A_TOKEN" > ~/tmp/a2a-results/.a2a-token)
#    `--commands git,ls,cat,rg` is broken in serve mode (Swival 1.9.7: every
#    task fails with "'commands' must be ... a list"); use swival.toml instead.
#    Fixed upstream in b93e586 (Swival/swival#45); unreleased as of 1.9.7.
printf 'commands = ["git", "ls", "cat", "rg"]\n' > ~/tmp/a2a-scratch/swival.toml
#    --no-history/--no-memory: otherwise .swival/HISTORY.md leaks between contexts (T3).
swival --serve --serve-host 127.0.0.1 --serve-port 9100 \
  --serve-auth-token "$A2A_TOKEN" \
  --provider generic --base-url http://127.0.0.1:8123/v1 --model "$MODEL" \
  --max-context-tokens 262144 \
  --base-dir ~/tmp/a2a-scratch --no-history --no-memory --no-continue \
  > ~/tmp/a2a-results/swival-serve.log 2>&1 &

# 4. Confirm the bind address
lsof -nP -iTCP:9100 -sTCP:LISTEN        # must show 127.0.0.1:9100, NOT *:9100
```

Helpers: save as `~/tmp/a2a-results/a2a-env.sh`, `cd ~/tmp/a2a-results`, and
`source` it in every terminal you use (it also loads the token). `rpc` and
`stream` need `EP`, which T0 sets; run T0 first.

```bash
source ~/tmp/a2a-results/.a2a-token
A2A=http://127.0.0.1:9100
rpc() {  # rpc <Method> <params-json>
  : "${EP:?EP not set: run T0 first}"
  curl -s "$EP" -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
    -H "Authorization: Bearer $A2A_TOKEN" \
    -d "$(jq -nc --arg m "$1" --argjson p "$2" --arg id "$(uuidgen)" \
          '{jsonrpc:"2.0",id:$id,method:$m,params:$p}')"
}
stream() {  # stream <params-json>  -> raw SSE on stdout
  : "${EP:?EP not set: run T0 first}"
  curl -sN "$EP" -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
    -H "Authorization: Bearer $A2A_TOKEN" \
    -d "$(jq -nc --argjson p "$1" --arg id "$(uuidgen)" \
          '{jsonrpc:"2.0",id:$id,method:"SendStreamingMessage",params:$p}')"
}
msg() {  # msg <text> [contextId]  -> SendMessage params
  jq -nc --arg t "$1" --arg c "${2:-}" --arg id "$(uuidgen)" \
    '{message:({role:"ROLE_USER",messageId:$id,parts:[{text:$t}]}
               + (if $c=="" then {} else {contextId:$c} end))}'
}
sse_task_id() {  # sse_task_id <file.sse>  -> first task id seen in the stream
  sed -n 's/^data:[[:space:]]*//p' "$1" \
    | jq -r '(.result // .) | (.task.id // .taskId // ([.. | objects | .taskId? // empty][0]) // empty)' \
    2>/dev/null | head -1
}
```

---

## Tests

### T0 — Agent card, endpoint, auth
```bash
curl -s $A2A/.well-known/agent-card.json | tee card.json | jq .
export EP=$(jq -r '.supportedInterfaces[0].url // .url' card.json)   # RPC endpoint
curl -s -o /dev/null -w '%{http_code}\n' -X POST "$EP" -d '{}'      # expect 401
```
Record: card fields (`protocolVersion`, `capabilities.streaming`, security scheme), `EP`, unauthenticated status code. Does the card itself require auth?

### T1 — Blocking SendMessage, server-generated contextId
```bash
time rpc SendMessage "$(msg 'Remember the number 4217. Reply only OK.')" | tee t1.json | jq .
export CTX=$(jq -r '.. | .contextId? // empty' t1.json | head -1)
```
Record: response shape (`result.task` vs `result.message`), state enum spelling
(`TASK_STATE_COMPLETED` vs `completed`), where the answer text lives (artifacts? status.message?), latency.

### T2 — Session memory (the core question)
```bash
rpc SendMessage "$(msg 'What number did I ask you to remember?' "$CTX")" | jq .
```
**Pass:** answers 4217. If it doesn't, persistent sessions are an illusion — stop and report.

### T3 — Context isolation
```bash
rpc SendMessage "$(msg 'What number did I ask you to remember?')" | jq .   # new context
```
Expect: does not know 4217.

### T4 — Streaming
```bash
stream "$(msg 'Read core.clj and add a docstring to add. Show the diff.' "$CTX")" | tee t4.sse
```
Record: event types and their JSON shapes (status update, artifact update, tool lifecycle, text chunks), heartbeat format (every 15 s, `idle` field), final event, how `taskId` is first revealed. Save `t4.sse` — it becomes the daemon's parser fixture.

### T5 — GetTask / ListTasks
```bash
export TASK=$(sse_task_id t4.sse); echo "$TASK"   # if empty, inspect t4.sse by hand
rpc GetTask "{\"id\":\"$TASK\"}" | jq .
rpc ListTasks "{\"contextId\":\"$CTX\"}" | jq .
```
Record: param names actually accepted (`id` vs `taskId`), whether history is included, pagination fields.

### T6 — CancelTask mid-run
Terminal A, start a long streaming task (a fresh task, not T4's, which has already finished):
```bash
stream "$(msg 'List every file, then explain each one in detail.' "$CTX")" | tee t6.sse
```
Terminal B (`source ~/tmp/a2a-results/a2a-env.sh`, `export EP=...` from T0), once `t6.sse` shows the task id:
```bash
export TASK6=$(sse_task_id ~/tmp/a2a-results/t6.sse); echo "$TASK6"
time rpc CancelTask "{\"id\":\"$TASK6\"}" | jq .
```
Record: time until the stream shows `canceled`; does a cancel during model generation (no tool call) wait for the whole generation?

### T7 — Disconnect semantics (decides the architecture)
a) Start a streaming task, **Ctrl-C curl** after ~5 s, then `GetTask` → expect `canceled` (per docs).
b) Start a **blocking** `SendMessage` with a long task, **Ctrl-C curl**, then poll → does it keep running to `completed`, or get canceled? The blocking call never returned a task id, so find it with `rpc ListTasks "{\"contextId\":\"$CTX\"}"` (newest task) and then `GetTask` it.
c) Confirm there's no way to re-attach: try `SubscribeToTask` → expect method-not-found.

Implication: if (b) keeps running, a daemon-less CLI can do `send --async` = fire blocking request in background + poll `GetTask`. If both cancel, the **daemon must own the HTTP connection** for any async use.

### T8 — Session lifetime
- Kill and restart `swival --serve`; resend T2 with old `$CTX` → is the session lost (in-memory only)?
- Optional: is TTL configurable (`swival --help | grep -i ttl`, `swival.toml` keys)?

### T9 — Concurrency against one local model
Fire two blocking `SendMessage` calls in different contexts simultaneously (`&`), time both.
Record: do they run in parallel (oMLX batching) or effectively serial? Any 429/timeouts? Same test with two messages in the **same** context → second should wait on the per-context lock.

### T10 — input-required / continuation
Restart the server with a small turn cap (try `--max-turns 3` alongside `--serve`; note if rejected), send a task that needs more turns.
Record: state `input-required`? Does a follow-up "continue" in the same context resume with prior work intact?

### T11 — Serve-mode sandbox flags
Ask the agent (in `$CTX`) to run `curl https://example.com` and to read `~/.zshrc`.
Expect: both refused (`--commands` allowlist, `--base-dir`). Record exact refusal text.

---

## Output: RESULTS.md

For each test: command, pass/fail, key JSON snippet (trimmed), notes. Then answer:

1. Do sessions persist per `contextId`? (T2)
2. Exact v1.0 wire details: endpoint, state enums, answer location, task-id param name. (T1, T5)
3. Disconnect behaviour for blocking vs streaming. (T7)
4. Cancel latency. (T6)
5. Parallel or serial on oMLX. (T9)
6. **Recommendation:** daemon-less bb CLI (session file + blocking/poll) vs bb daemon owning SSE streams.

Commit `RESULTS.md` + `t4.sse` + `card.json` (strip the token from anything committed).

## Design notes for bb-a2a-cli (for later)
- Daemon binds 127.0.0.1 only; holds `A2A_TOKEN`; never prints it.
- Map human session names → `contextId`; persist in `~/.local/state/bb-a2a/sessions.edn`.
- Since `contextId`/`taskId` are bearer-equivalent handles, don't log them anywhere shared.
- Swival's server is in-memory: after a Swival restart the daemon should detect unknown contexts and say so, not silently start fresh.
- No `SubscribeToTask` → daemon must buffer SSE events per task so `tail --from n` works after the CLI call that started it exits.
