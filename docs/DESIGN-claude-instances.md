# Claude Code instances under nono, run by a bb daemon — design note

Status: idea plus a working spike (2026-12-02). Nothing here is built into `a2a` yet.
Scripts: [spike/claude-pipe/](../spike/claude-pipe/).

---

## Goal

An orchestration setup where a bb daemon starts Claude Code worker instances on demand, each in
its own nono sandbox with its own policy, and an orchestrator (a human, or Claude Code itself)
drives them from the CLI with bb scripts, the way bb-nrepl-cli drives nREPL. nono is the hard
guardrail that keeps each worker inside its directory; Claude Code's own permission check is a
second layer.

Same mental model as the Swival work: a worker session is a REPL, a prompt is an eval.

## Shape

```mermaid
flowchart LR
  O[orchestrator: a2a / bb scripts] -- A2A or local RPC --> D[bb daemon]
  D -- stdin/stdout stream-json --> A[nono policy A: claude -p]
  D -- stdin/stdout stream-json --> B[nono policy B: claude -p]
  A -. rw .-> WA[(work dir A)]
  B -. ro .-> WB[(work dir B)]
```

- **Daemon:** one long-running bb process. It owns the worker processes and their pipes, so a
  worker keeps its conversation between CLI calls (unlike Swival, Claude Code has no server
  mode of its own to hold it).
- **Worker:** `nono run <policy> -- claude -p --input-format stream-json --output-format
  stream-json --verbose …`, started by the daemon, cwd = its work dir. One process is one
  conversation; it reads one JSON message per line and answers with events ending in `result`.
- **Front end:** the daemon speaks A2A (or a small local RPC), so the existing `a2a` CLI and
  its sessions, `tasks`, `cancel` and exit codes work unchanged against it. A worker maps to an
  A2A context; a prompt maps to a task.

## The worker protocol (what the spike used)

- Input line: `{"type":"user","message":{"role":"user","content":"…"}}`.
- Output events, one JSON object per line: `system` (`init`, hooks), `assistant`, `user` (tool
  results), `rate_limit_event`, then `result` with `result`, `session_id`, `is_error` and
  `total_cost_usd`. A turn is done at `result`; the process waits for the next input line.
- Closing stdin ends the process with exit 0.
- Useful flags: `--model`, `--tools` (which tools exist), `--allowedTools` (which run without
  asking), `--add-dir`, `--resume SESSION` to continue after a restart.

## Spike results (2026-12-02, Claude Code 2.1.335, nono 0.82.0)

1. **Pipe:** bb ↔ nono ↔ Claude works: two turns in one process, the second remembered the
   first ("4217"), same `session_id`, exit 0 on stdin close.
2. **Cost:** with a fresh per-instance config dir, about $0.0006–0.001 per short haiku turn.
   The same turn with the user's own `~/.claude` cost about $0.11, because it loads their hooks,
   memory and settings.
3. **Two instances, two policies, run at the same time from one bb process:** A had `--allow
   workA`, B had only `--read workB`.

| Write                         | Expected | With Claude (both layers)    | Plain shell (nono only)     |
|-------------------------------|----------|------------------------------|-----------------------------|
| A → its own dir (read+write)  | allowed  | written                      | written                     |
| A → B's dir                   | denied   | blocked by Claude's check    | "Operation not permitted"   |
| B → its own dir (read-only)   | denied   | "operation not permitted"    | "Operation not permitted"   |
| B → A's dir                   | denied   | blocked by Claude's check    | "Operation not permitted"   |

Results were checked on disk from outside the sandboxes. The plain-shell runs show nono blocks
every denied write on its own; with Claude, its permission check stopped the cross writes first.

## Lessons for the daemon

- **Keep instance dirs out of `/tmp` and `$TMPDIR`.** nono's default profile makes
  `/private/tmp` and `/private/var/folders` writable for every sandboxed process, so dirs there
  are shared by all instances (the first spike run "passed" every write for that reason). Use
  e.g. `~/tmp/a2a-work/` or a dir under the state dir. `/tmp` itself stays a shared channel
  between instances; a stricter profile would close it.
- **One config dir per instance** (`CLAUDE_CONFIG_DIR`), granted to that instance only. Sharing
  `~/.claude` would let a worker change the settings, hooks and memory that the user's own
  sessions run with, and those run outside any sandbox.
- **Auth by token, Keychain blocked.** nono denies the macOS Keychain by default, and a fresh
  config dir isn't logged in anyway. Pass `CLAUDE_CODE_OAUTH_TOKEN` (from
  `claude setup-token`) in the environment, read from a 0600 file outside every work dir. The
  daemon never logs it.
- **Clean environment.** Start workers with a small allowlisted env (`HOME PATH TERM USER
  LOGNAME TMPDIR SHELL`, the token, `CLAUDE_CONFIG_DIR`,
  `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1`). Without `USER`/`LOGNAME` Claude reports "Not
  logged in".
- **Network:** `--allow-domain api.anthropic.com` puts nono in proxy mode and Claude works
  through it; nothing else is reachable.
- **Read Claude's binary:** the policy needs `--read ~/.local/bin --read ~/.local/share/claude`
  (where the native install lives).
- **Never block waiting for output before sending.** Claude prints nothing until the first
  message arrives; `line-seq` reads its first line eagerly and deadlocked the spike. Read each
  worker's stdout on its own thread (or wrap in `lazy-seq`).
- **Keep Claude's permission check on.** Pre-approve the tools a worker needs with
  `--allowedTools` and let nono be the hard boundary. Running with
  `--dangerously-skip-permissions` was refused by Claude Code's safety classifier in the spike,
  and it is the wrong default anyway: two layers are better than one.
- **Process tree:** stopping a worker means stopping nono, Claude and any commands Claude
  started (the same `kill-tree!` logic as `a2a stop`).

## Proposed daemon API (sketch)

| Command                                      | Does                                                  |
|----------------------------------------------|-------------------------------------------------------|
| `a2a claude start NAME DIR [--policy P]`     | start a worker under nono in DIR, record it           |
| `a2a send -s NAME TEXT`                      | one turn; stream events to stderr, answer to stdout   |
| `a2a cancel …`                               | interrupt the turn (signal, or close and `--resume`)  |
| `a2a claude ls` / `a2a claude stop NAME`     | list / stop workers, with cost so far                 |

- A policy is a named nono flag set (`rw` = `--allow DIR`, `ro` = `--read DIR`, plus extra
  grants), shown by `ls`, so the orchestrator knows what each worker can touch.
- The daemon keeps a per-worker event log under the state dir, so `tail` works (the thing the
  Swival setup couldn't do without a daemon).
- Same isolation recipe as for Swival: a worker that writes code gets its own `--no-local` clone
  on a work branch; the orchestrator fetches the branch back.

## Open questions

- Front end: speak A2A (reuse `a2a` unchanged, and other A2A clients such as Gemini CLI could
  call the workers) or a simpler local RPC like bb-nrepl-cli's daemon?
- Same CLI (`a2a claude …`) or a separate tool?
- Cancel: does Claude Code in stream-json mode accept an interrupt message, or do we kill the
  process and `--resume` the session?
- A stricter nono profile without the shared `/tmp` grant: does Claude Code still run?
- Budget: stop a worker when its `total_cost_usd` passes a limit?
- Briefing a worker: per-instance `CLAUDE.md` in its config dir, or a system prompt flag?

## Decisions

- 2026-12-02 — Spike first, before any design commitment: the pipe protocol, nono policies per
  instance and the auth setup all had to be proven (they are).
