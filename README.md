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
export A2A_TOKEN_FILE=~/tmp/a2a-results/.a2a-token   # or A2A_TOKEN, or --token-file
bb a2a send -s demo --new "Remember the number 4217. Reply only OK."
bb a2a send -s demo "What number did I ask you to remember?"
bb a2a send -s demo --stream "Run the tests and summarise failures."   # progress on stderr
bb a2a tasks -s demo          # tasks in the session's context
bb a2a send -s demo --edn "…" # one EDN map, for scripts and coding agents
bb a2a help
```

Install as a command: `bbin install io.github.franks42/bb-a2a-cli` (gives `a2a`).
Server URL: `--url` or `A2A_URL`, default `http://127.0.0.1:9100`. Sessions are stored in
`~/.local/state/bb-a2a/sessions.edn` (no secrets).

## Tests

```bash
bb test   # fixture unit tests + CLI tests against a fake A2A server; no model needed
```

Defaults: everything binds to 127.0.0.1; bearer auth always on.
