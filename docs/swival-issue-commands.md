`--commands` list parsing differs between code paths

Claude and I found this while testing `swival --serve` on 1.9.7 (`ed807d6`).

### Root cause — one setting, two parsers

The same `--commands` value goes through two separate implementations depending on the mode:

| Mode          | Where `--commands` becomes a policy                                              | Comma string handling                         |
|---------------|----------------------------------------------------------------------------------|-----------------------------------------------|
| CLI / REPL    | `agent.py:10418-10458` (own copy of the policy logic)                            | split inline; empty result → **unrestricted** |
| Serve, ACP    | `config.py:1277` passes the raw value → `Session.__init__`, `session.py:541-569` | not split at all → `ConfigError` per task     |
| `swival.toml` | list goes straight to `Session`                                                  | n/a (already a list) — works                  |

`agent.py:10418-10458` and `session.py:541-569` are two copies of the same "commands value → `CommandPolicy`" logic, and they have drifted apart.

One consequence is security-sensitive: in CLI mode, a `--commands` value that parses to an empty list (e.g. `""` from an unset variable) silently removes all command restrictions instead of allowing none or failing.

The user-facing contract of `--commands` should not depend on the mode it's used in. All paths (CLI, serve, ACP and config files) should go through **one** parser and **one** policy builder, so the same input always yields the same policy. Fixing each difference in place would leave the two copies free to drift again.

I have steps to reproduce both differences and a sketch of the fix, and I'm happy to elaborate or send a PR.
