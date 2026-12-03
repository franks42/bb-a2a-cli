# bb-a2a-cli

Babashka CLI for talking to A2A (Agent2Agent) agents through persistent
sessions — same pattern as [bb-nrepl-cli](https://github.com/franks42/bb-nrepl-cli):
a bb daemon owns the A2A connections/streams, bb scripts give an EDN-emitting
CLI usable by humans and coding agents (Claude Code).

First target: [Swival](https://swival.dev) (`swival --serve`) backed by a local
model (Inkling-2-Mini via oMLX).

Mental model: a persistent A2A session is a REPL —
`contextId` ≈ nREPL session, `SendMessage` ≈ eval, streaming ≈ out/err,
`CancelTask` ≈ interrupt.

## Status

v1 in progress: daemon-less CLI `a2a` (see [docs/DESIGN.md](docs/DESIGN.md)). It's based on the
curl tests in [docs/HANDOFF-swival-a2a-test-plan.md](docs/HANDOFF-swival-a2a-test-plan.md) and
their results in [docs/RESULTS.md](docs/RESULTS.md).

## Usage

```bash
cd ~/work/myproj
a2a start --model Inkling-2-Mini-oQ4e-mtp      # swival --serve here, sandboxed, own token
a2a ls                                         # started servers and their status
a2a send -s demo --new "Remember the number 4217. Reply only OK."
a2a send -s demo "What number did I ask you to remember?"
a2a send -s demo --stream "Run the tests and summarise failures."   # progress on stderr
a2a tasks -s demo          # tasks in the session's context
a2a send -s demo --edn "…" # one EDN map, for scripts and coding agents
a2a stop                                       # stop the server for this dir
a2a help
```

`a2a start` needs a command allowlist in the work dir's `swival.toml` (without one Swival
allows every command), e.g. `commands = ["ls", "cat", "grep", "git"]`; `--allow-all-commands`
overrides. It refuses `/`, `$HOME` and its parents.

Commands find the server started for the current directory (or its nearest parent). For a
server you started yourself, use `--url` with `--token-file`, `A2A_TOKEN` or `A2A_TOKEN_FILE`.
Model defaults go in `~/.config/bb-a2a/config.edn`, e.g.
`{:model "Inkling-2-Mini-oQ4e-mtp" :max-context-tokens 262144}`.

Install the `a2a` command with `bbin install io.github.franks42/bb-a2a-cli`, or run it from a
checkout with `bb --config /path/to/bb-a2a-cli/bb.edn a2a …`.
State (sessions, server records, tokens, logs) lives in `~/.local/state/bb-a2a/`, never in
the work directory.

### Letting Swival work on its own branch

Give it a separate clone (not a `git worktree`, whose `.git` points into the project), and
fetch its branch back from the project; see [docs/DESIGN.md](docs/DESIGN.md) for why.

```bash
PROJ=$PWD; WS=~/tmp/a2a-work/$(basename "$PROJ")-TASK      # commit first: a clone sees commits only
git clone --no-local -b "$(git -C "$PROJ" branch --show-current)" "$PROJ" "$WS"
git -C "$WS" switch -c swival/TASK
cp "$PROJ/swival.toml" "$WS/" 2>/dev/null                  # or write an allowlist
a2a start "$WS"                      # ... a2a send ...; a2a stop "$WS"
git -C "$PROJ" fetch "$WS" swival/TASK:swival/TASK   # review, then merge or drop
```

After Swival has worked in `$WS`, don't run git inside it: its `.git/config` is agent-written.

## Tests

```bash
bb test   # fixture unit tests + CLI tests against a fake A2A server; no model needed
```

Defaults: everything binds to 127.0.0.1; bearer auth always on.
