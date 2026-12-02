# Swival bug report: `--commands` allowlist

Draft for upstream (github.com/Swival/swival). Two related bugs in how the comma-separated
`--commands` value is handled. Found while testing `swival --serve` for an A2A client.

- Swival 1.9.7 (Homebrew), `master` at `ed807d6`; macOS, Python 3.14.
- Model: local OpenAI-compatible server (`--provider generic`); the bugs don't depend on the model.

---

## Bug 1 — `--commands a,b,c` breaks every task in `--serve` mode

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

### Cause

- CLI path splits the string: `swival/agent.py:10446-10448`
  (`cmd_list = sorted(c.strip() for c in cmds.split(",") if c.strip())`).
- Serve (and ACP) build `Session` kwargs with `args_to_session_kwargs()`, which passes
  `args.commands` through unchanged (`swival/config.py:1277`, listed in `_DIRECT`).
- `Session.__init__` accepts only `"all"`, `"none"`, `"ask"` or a `list`, and raises on a
  string (`swival/session.py:566-569`). Sessions are created lazily per context, so the error
  shows up per task rather than at startup.
- ACP mode uses the same `args_to_session_kwargs()` path, so it is probably affected too
  (not tested).

### Workaround

Put the allowlist in `<base-dir>/swival.toml` as a list and drop the flag:

```toml
commands = ["git", "ls", "cat", "rg"]
```

---

## Bug 2 — empty `--commands` allowlist fails open (CLI mode)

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

### Cause

`swival/agent.py:10449-10458`: when the split list is empty, the `else` branch sets
`commands_unrestricted = True` and `CommandPolicy("full")`.

(`Session` itself is fine here: an empty `list` gives an allowlist with nothing in it.)

---

## Suggested fix

Parse the string once, in one place, and use the result in both paths:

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

- Call it from `args_to_session_kwargs()` for `"commands"` (fixes bug 1 for serve and ACP).
- Use it in the CLI branch in `agent.py` instead of the inline split, removing the fail-open
  `else` (fixes bug 2).
- Tests: serve-mode `SendMessage` with `--commands a,b` completes; `--commands ""` and `","`
  are rejected.

## Open questions

- File as one issue or two? They share a fix, but bug 2 is a security-relevant fail-open and may
  deserve its own title.
- Include the A2A notes from our testing (e.g. `--network provider-only` closing the builtin
  sandbox gaps) or keep the report to these two bugs?
