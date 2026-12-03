# bb-a2a-cli — design (v1, daemon-less)

Based on the Swival test results in [RESULTS.md](RESULTS.md) (Answers, Implications).

---

## Shape

- One bb CLI, `a2a`, no daemon. Each call is one or a few HTTP requests to the A2A server.
- Named sessions map to a server `contextId`, stored in a local EDN file.
- Blocking `SendMessage` by default; `--stream` uses `SendStreamingMessage` and prints progress
  to stderr while it waits.
- A daemon comes later, only if we need `tail` of a task started by an earlier call (no
  `SubscribeToTask` in Swival, so only a process holding the SSE connection can see progress).

## Commands

| Command                       | A2A call(s)                         | Prints                                   |
|-------------------------------|-------------------------------------|------------------------------------------|
| `a2a card`                    | `GET /.well-known/agent-card.json`  | the card                                 |
| `a2a send TEXT` (`-` = stdin) | `ListTasks` check, `SendMessage`    | the answer text                          |
| `a2a send --stream TEXT`      | `SendStreamingMessage`              | progress on stderr, answer on stdout     |
| `a2a tasks`                   | `ListTasks {contextId}`             | one line per task: id, state, first text |
| `a2a task ID`                 | `GetTask {id}`                      | the task                                 |
| `a2a cancel ID`               | `CancelTask {id}`                   | the state after the request              |
| `a2a sessions`                | none (local file)                   | name → contextId, last task              |
| `a2a forget NAME`             | none (local file)                   | removes the local mapping                |
| `a2a start [DIR] [-- ARGS]`   | launches `swival --serve` in DIR    | url, pid, model, log                     |
| `a2a stop [DIR]`              | stops the server for DIR / cwd      | outcome                                  |
| `a2a ls`                      | card check per started server       | status, url, pid, model, dir             |

Common options:

- `-s, --session NAME`: session name, default `default`. `--new` starts a fresh context under
  that name.
- Which server: `--url URL`, else `--dir DIR`, else env `A2A_URL`, else the server started for
  cwd or its nearest parent, else `http://127.0.0.1:9100`. The RPC endpoint is read from the
  agent card (`supportedInterfaces[0].url`), not assumed.
- Token: for a server we started, its own token file. With `--url`/`A2A_URL`:
  `--token-file PATH`, else env `A2A_TOKEN`, else env `A2A_TOKEN_FILE` (a file holds the bare
  token or an `export A2A_TOKEN=…` line). Never printed, never written to the session file.
- `--edn`: print one EDN map instead of plain text (for scripts and coding agents).
- `--timeout SECS`: HTTP timeout for `send`, default 900.

## Output and exit codes

- Plain mode: answer text on stdout; errors on stderr.
- `--edn`: `{:session :context-id :task-id :state :text}`; errors as `{:error {:code :message}}`.

| Exit | Meaning                                                              |
|------|----------------------------------------------------------------------|
| 0    | task `completed` (or a non-send command succeeded)                   |
| 1    | usage, transport, auth, RPC or rate-limit error                      |
| 2    | task ended `failed`, `canceled`, `rejected` or `input-required`      |
| 3    | session lost: server no longer knows a context we used before        |

## Behaviour from the test results

- **Session lost (T8):** Swival silently accepts an unknown `contextId` as a new session. Before
  sending on a session that has a recorded task, `send` runs `ListTasks`; an empty list means
  the server restarted, so exit 3 and suggest `--new`. `tasks` does the same check.
- **Timeout (T7b):** a blocking request that times out on our side keeps running on the
  server. Say so and point at `a2a tasks`.
- **Client-generated `contextId`:** a new session gets a `contextId` made by `a2a` and recorded
  *before* the request is sent (Swival accepts unknown ids as new sessions, T8). So
  `a2a tasks -s NAME` sees a long task while it runs, and a timeout or Ctrl-C still leaves a
  usable session. If a server answers with a different id, `a2a` records that one and says so.
- **Stream disconnect cancels (T7a):** Ctrl-C during `send --stream` cancels the task. Say so in
  the help.
- **Cancel (T6):** the state flips at once, but the model call finishes first; `cancel` prints
  "cancel requested".
- **Turn cap (T10):** `failed` with text after hitting the turn cap is resumable with another
  `send` ("continue") in the same session. Exit 2, and the text is still printed.
- **Rate limit (T9):** 60 RPC/min, HTTP 429 / `-32003`; report it plainly. `send` uses at most
  two RPCs.

## Files

- `src/bb_a2a_cli/client.clj`: stateless A2A JSON-RPC client (card, rpc, SSE parser).
- `src/bb_a2a_cli/sessions.clj`: session store at `~/.local/state/bb-a2a/sessions.edn`
  (`$XDG_STATE_HOME` honoured), keyed by server URL, then session name.
- `src/bb_a2a_cli/main.clj`: the CLI.
- `test/`: unit tests on [fixtures/](fixtures/) and an integration test against a fake A2A
  server (http-kit), so `bb test` needs no model.

## Starting Swival per directory

One `swival --serve` has one base dir: every session on it works there, `swival.toml` comes from
there, and nono confines the agent to it. So the directory is the security boundary and picks
the server. Without `--base-dir`, Swival auto-detects the project root, so starting it in a
subdirectory can widen access to the whole repo.

- `a2a start [DIR]` (default: cwd) launches Swival detached, with cwd = DIR and
  `--base-dir DIR`, plus the safe defaults: `127.0.0.1`, a free port, a fresh token in a 0600
  file under the state dir (outside DIR), `--no-history --no-memory --no-continue`,
  `--network provider-only`, log file under the state dir.
- It records `{dir → url, port, pid, token-file, log}` in the state dir.
- Other commands find the server from cwd: the recorded dir that is cwd or its nearest
  ancestor (like `.nrepl-port` discovery). `--dir DIR` or `--url` overrides.
- `a2a stop [DIR]`, `a2a ls` (status per server: running / not responding / dead).
- Sessions of a started server are keyed by its dir, not its URL, so after a restart on a new
  port the session-lost check still fires.
- Refuses `/`, `$HOME` or any parent of it, and any dir containing the state dir (the token
  would be inside the agent's reach).
- Refuses a dir whose `swival.toml` has no `commands` allowlist: Swival 1.9.7 then allows
  every command. `--allow-all-commands` (or `:allow-all-commands true` in config) overrides;
  `start` prints which applies. The check reads lines, not TOML.
- `stop` kills Swival and then any leftover descendants (agent commands under nono). It drops
  the record and token only when the server is known to be gone; a pid whose command line
  can't be read is not killed, and the record stays.
- Session and server files are updated under a file lock, and `start` holds a per-dir lock,
  so parallel `a2a` calls don't lose records or start two servers for one dir.
- Known limit: Swival 1.9.7 takes the token only as `--serve-auth-token`, so it shows in `ps`
  to other local users. Fine on a single-user Mac; worth an upstream request (env var or file).
- Model settings (provider, base URL, model, max context) from `~/.config/bb-a2a/config.edn`,
  overridable by flags; extra Swival args after `--` (DIR goes before `--`).
- Isolation (own checkout on a work branch) is the orchestrator's job, not `a2a`'s: Claude
  knows which branch, task name and whether isolation is needed at all. `a2a start WS` just
  takes the directory. A branch alone isn't enough: one directory has one checkout.
  - Use a clone, not a `git worktree`: a worktree's `.git` points into the project's `.git`,
    so nono would need write access there, and the agent could plant hooks or config that run
    outside the sandbox later.
  - Clone with `--no-local`: a plain local clone hard-links object files, so a sandboxed
    write in the clone could alter the project's objects.
  - Commit first: a clone sees commits only, not uncommitted changes.
  - After Swival has worked in WS, don't run git *inside* WS outside the sandbox (e.g.
    `git -C "$WS" status`): its `.git/config` is agent-written and can name commands git
    will run (`core.fsmonitor`, hooks). Fetch from PROJ instead.
  - Recipe (also in README):

```bash
PROJ=$PWD; WS=~/tmp/a2a-work/$(basename "$PROJ")-TASK
git clone --no-local -b "$(git -C "$PROJ" branch --show-current)" "$PROJ" "$WS"
git -C "$WS" switch -c swival/TASK
a2a start "$WS"                      # ... a2a send ...; a2a stop "$WS"
git -C "$PROJ" fetch "$WS" swival/TASK:swival/TASK   # review, then merge or drop
```

  - If the recipe gets repeated a lot, wrap it later as `a2a workspace` (a separate command,
    so `start` stays simple).
- Still no daemon of our own: Swival is the long-running process; `a2a` only starts and finds it.

## Later

- `send --async`: start a detached blocking request and return at once; poll with `tasks`
  (the client-generated `contextId` makes the task findable from the start).
- Daemon owning SSE connections, for `tail` and background streaming.
- Interactive REPL (`a2a repl`) like `nrepl-repl`.

## Open questions

- Command name: `a2a` (short) or `bb-a2a`?
- Default output: plain text for humans with `--edn` opt-in (current plan), or EDN by default
  like `nrepl-direct --output edn`?
- Default session name `default` when `-s` is omitted, or require `-s`?
- `send --async` in v1, or after the basics are in use?
- Isolation stays a recipe the orchestrator runs (proposal), not an `a2a` flag?
- Ask Swival to accept the serve token from an env var or file (so it's not in `ps`)?
- Brief the worker: `a2a send --new` prepends a short brief built from the server record
  (base dir, allowed commands, network policy, "no human: don't ask, finish with an answer",
  where to write output, don't commit). Alternative: a generated skill passed via
  `--skills-dir` from the state dir. Plus an `a2a` skill for Claude (the orchestrator).
  - The real nono policy is readable: sandboxed children get `NONO_CAP_FILE` (JSON: fs grants,
    `net_blocked`, allowed domains/commands), and `nono why --self --path P --op read|write`
    or `--host H --port N` answers ALLOWED/DENIED with the reason. `a2a start` could build the
    brief from it.
- Does Swival re-read `swival.toml` per task? The agent can write the base dir, so if it does,
  the agent could widen its own allowlist (from the Swival review). To check before relying on
  the allowlist.
  - Checked 2026-12-02 (Swival 1.9.7, source and live): no re-read, it's loaded once at
    startup; the agent's file tools refuse to write `swival.toml`. Allowed commands that can
    write files are not covered by that guard (details sent privately to the Swival
    maintainer). Proposal: `start` records a hash of `swival.toml` and refuses or warns when
    it changed since the last start. Rechecked 2026-12-03 on Swival 1.9.8: unchanged.

## Decisions

- 2026-12-02 — Start daemon-less (RESULTS.md, Answer 6): blocking requests survive disconnect,
  and there is no text streaming to lose.
- 2026-12-02 — Build `a2a start/stop/ls`, one server per work dir, found from cwd: the dir is the
  sandbox boundary, so it should pick the server. `ls`, not `servers`/`list` (Frank: either).
- 2026-12-02 — Generate the `contextId` client-side and record it before sending: a long
  blocking review was invisible to `a2a tasks` until it finished.
- 2026-12-02 — `start` requires a `swival.toml` allowlist unless `--allow-all-commands`: without
  one Swival allows every command, silently (Swival review #1).
- 2026-12-02 — Unknown options are an error: a typo like `--sesion` silently used the `default`
  session (Swival review #7).
