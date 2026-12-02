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

Exploration. Start with [docs/HANDOFF-swival-a2a-test-plan.md](docs/HANDOFF-swival-a2a-test-plan.md):
verify Swival's A2A server behaviour with curl before writing any code.

Defaults: everything binds to 127.0.0.1; bearer auth always on.
