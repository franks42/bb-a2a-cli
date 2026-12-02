# Swival bug report: `--commands` list parsing differs between code paths

Draft for upstream (github.com/Swival/swival). One bug: the comma-separated `--commands` value
is turned into a command policy by **different code in different modes**, and the copies
disagree. That produces two unexpected behaviours, one of them security-relevant. Found while
testing `swival --serve` for an A2A client.

**Suggested title:** `--commands` list parsing: not applied in serve/ACP mode, empty allowlist
fails open in CLI mode

- Swival 1.9.7 (Homebrew), `master` at `ed807d6`; macOS, Python 3.14.
- Model: local OpenAI-compatible server (`--provider generic`); the bug doesn't depend on the model.

---

## Root cause — one setting, two parsers

The same `--commands` value goes through two separate implementations depending on the mode:

| Mode          | Where `--commands` becomes a policy                                   | Comma string handling                       |
|---------------|-----------------------------------------------------------------------|---------------------------------------------|
| CLI / REPL    | `agent.py:10418-10458` (own copy of the policy logic)                 | split inline; empty result → **unrestricted** |
| Serve, ACP    | `config.py:1277` passes the raw value → `Session.__init__`, `session.py:541-569` | not split at all → `ConfigError` per task   |
| `swival.toml` | list goes straight to `Session`                                       | n/a (already a list) — works                |

`agent.py:10418-10458` and `session.py:541-569` are two copies of the same "commands value →
`CommandPolicy`" logic, and they have drifted apart:

- The `Session` copy never learned to split a comma string (symptom A).
- The CLI copy treats an empty split result as "no restriction" (symptom B); the `Session` copy
  treats an empty list as "allow nothing".

**The point of this report:** the user-facing contract of `--commands` should not depend on the
mode it's used in. All paths (CLI, serve, ACP, and config files) should go through **one**
parser and **one** policy builder, so the same input always yields the same policy. Fixing each
symptom in place would leave the two copies free to drift again.

---

## Symptom A — `--commands a,b,c` breaks every task in `--serve` mode

### Summary

In serve mode, `--commands git,ls,cat,rg` is accepted at startup, but every A2A task then fails
immediately with:

```
Internal error: 'commands' must be 'all', 'none', 'ask', or a list of command names, got 'git,ls,cat,rg'
```

The same flag works in normal CLI mode.

### Steps to reproduce

```bash
swival --serve --serve-host 127.0.0.1 --serve-port 9100 --serve-auth-token "$TOKEN" \
  --provider generic --base-url http://127.0.0.1:8123/v1 --model "$MODEL" \
  --base-dir /tmp/scratch --commands git,ls,cat,rg

curl -s http://127.0.0.1:9100/ -H 'Content-Type: application/json' -H 'A2A-Version: 1.0' \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"jsonrpc":"2.0","id":"1","method":"SendMessage",
       "params":{"message":{"role":"ROLE_USER","messageId":"m1","parts":[{"text":"Reply only OK."}]}}}'
```

### Expected

Task completes; agent may run only `git`, `ls`, `cat`, `rg`.

### Actual

```json
{"result": {"status": {"state": "failed",
  "message": {"parts": [{"type": "text",
    "text": "Internal error: 'commands' must be 'all', 'none', 'ask', or a list of command names, got 'git,ls,cat,rg'"}]}}}}
```

### Where

- CLI path splits the string: `swival/agent.py:10446-10448`
  (`cmd_list = sorted(c.strip() for c in cmds.split(",") if c.strip())`).
- Serve (and ACP) build `Session` kwargs with `args_to_session_kwargs()`, which passes
  `args.commands` through unchanged (`swival/config.py:1277`, listed in `_DIRECT`).
- `Session.__init__` accepts only `"all"`, `"none"`, `"ask"` or a `list`, and raises on a
  string (`swival/session.py:566-569`). Sessions are created lazily per context, so the error
  shows up per task rather than at startup.
- ACP mode uses the same `args_to_session_kwargs()` path, so it is probably affected too
  (not tested).
- Side note: in serve mode `--commands ""` should hit the same `ConfigError`, i.e. fail
  closed (from reading the code, not tested), unlike CLI mode (symptom B).

### Workaround

Put the allowlist in `<base-dir>/swival.toml` as a list and drop the flag:

```toml
commands = ["git", "ls", "cat", "rg"]
```

---

## Symptom B — empty `--commands` allowlist fails open in CLI mode (security-relevant)

### Summary

`--commands ""` or `--commands ","` gives the agent **unrestricted** commands, the same as
`--commands all`. Someone who builds the list from a variable that ends up empty gets no
restriction at all, with no warning.

### Steps to reproduce

```bash
mkdir -p /tmp/empty-cmds && cd /tmp/empty-cmds && git init -q
for c in "" "," "ls"; do
  swival -q --provider generic --base-url http://127.0.0.1:8123/v1 --model "$MODEL" \
    --base-dir /tmp/empty-cmds --no-history --max-turns 4 --commands "$c" \
    "Use run_command to run exactly: whoami  Reply with only its output, or the exact error text."
done
```

### Expected

An empty allowlist either allows nothing (like `none`) or is rejected as a usage error.

### Actual

| `--commands` | Result                                                 |
|--------------|--------------------------------------------------------|
| `""`         | `<username>` — `whoami` ran                            |
| `","`        | `<username>` — `whoami` ran                            |
| `ls`         | `error: command 'whoami' is not in the allowed list.`  |

### Where

`swival/agent.py:10449-10458`: when the split list is empty, the `else` branch sets
`commands_unrestricted = True` and `CommandPolicy("full")`.

The `Session` copy of the same logic behaves differently: an empty `list` gives an allowlist
with nothing in it. Same input, opposite outcome, depending on the code path.

---

## Suggested fix

Make every code path use the same parsing and policy code, so `--commands` behaves the same in
CLI, REPL, serve and ACP modes and in config files.

1. **One parser** that turns the raw value (CLI string or config list) into a canonical value,
   and rejects an empty allowlist:

```python
# config.py (sketch)
def parse_commands_arg(value):
    if value is None or isinstance(value, list) or value in ("all", "none", "ask"):
        return value
    names = sorted({c.strip() for c in value.split(",") if c.strip()})
    if not names:
        raise ConfigError("--commands: empty allowlist; use 'none' to disable commands")
    return names
```

2. **Call it once, at argument/config resolution**, before the value reaches either the CLI
   loop or `args_to_session_kwargs()`. That fixes symptom A for serve and ACP.
3. **One policy builder:** move the "canonical value → `CommandPolicy`" logic into a single
   function used by both `Session.__init__` and the CLI path, and delete the duplicate in
   `agent.py:10418-10458`. That removes the fail-open `else` (symptom B) and stops the copies
   from drifting again.
4. **Tests** that run the same inputs through every mode and assert the same policy:
   - `"git,ls"` → allowlist `{git, ls}` in CLI, serve and ACP.
   - `""` and `","` → usage error in every mode.
   - `"all"`, `"none"`, `"ask"` and a config-file list → same policy in every mode.

## Open questions

- Include the A2A notes from our testing (e.g. `--network provider-only` closing the builtin
  sandbox gaps) or keep the report to this one issue?

## Decisions

- 2026-12-02 — File as **one issue**: one root cause (duplicated, diverging parsing/policy code)
  with two symptoms; symptom B flagged as security-relevant.
- 2026-12-02 — Filed as [Swival/swival#45](https://github.com/Swival/swival/issues/45): short
  root-cause version ([swival-issue-commands.md](swival-issue-commands.md)), symptoms left out,
  one sentence flagging the security-sensitive case; offered details and a PR.
- 2026-12-02 — **Fixed** by the maintainer in `b93e586` "Parse --commands once" (closed #45,
  22:56 UTC). Matches the suggested fix: `parse_cli_commands` is the argparse `type=` for every
  mode, an empty value is rejected ("can't be empty; pass --commands none"), the shared
  `resolve_command_policy` replaces the CLI copy, and `tests/test_command_policy.py` was added.
  Not yet released (latest is 1.9.7).
- 2026-12-02 — Lesson: the maintainer first asked "what doesn't work as documented?". Lead with
  the user-visible symptoms; the root-cause-only version needed a plain-language restatement
  (by a third-party "unclaude" account) before it landed.
