# Security policy

## Supported version

Security fixes target the latest `main` branch.

## Reporting

Do not open a public issue containing credentials, private source code, or
internal data. Use GitHub's private vulnerability reporting feature when it is
available for this repository.

Before reporting, remove API keys, access tokens, cookies, private URLs, local
usernames, and proprietary file contents from logs and screenshots.

## Security boundaries

The local repair console binds to IPv4 loopback. It checks Host and Origin, limits request bodies,
and accepts only bundled task IDs, enumerated modes and fixed seeds. It has no authentication,
user isolation, quotas across restarts or retention policy. Do not expose it through a proxy or
bind it to a public interface. Its database stores idempotency keys and past task evidence.
Use random keys without secrets and remove the local database only when you no longer need its data.

The repair tool reconstructs a small expression AST before compilation. It cannot dispatch general
CLI commands, access files or invoke MCP. Do not substitute an untrusted Python worker, model or
repository. Run all general-purpose coding agents and untrusted fixtures in an isolated environment.
Commands and stdio MCP servers inherit a small environment allowlist. Explicit MCP settings are
added afterward. This reduces accidental secret inheritance but cannot constrain OS-level access.
Concurrent plan nodes receive only four built-in read operations, independent of the planner's claims.

You Agent CLI applies a workspace path guard, basic command deny rules, command
timeouts, structured tool validation, and bounded outputs. These controls reduce
accidental damage; they are not a container or virtual-machine sandbox. Run the
agent with a least-privileged OS account and review changes before committing.

MCP servers and model providers are separate trust boundaries. Environment placeholders
prevent credentials from being committed, but a configured remote server can still receive
the arguments intentionally sent to its tools. Review each server configuration and use
least-privileged tokens.

The command tool starts processes in the workspace and does not invoke a shell string. This
does not prevent those processes from reading other files or using the network when the OS
account permits it. Use a container or VM when executing untrusted tasks.

Durable sessions are local, unencrypted task records under the ignored `.you-agent/` directory.
They can contain prompts, source text, and tool outputs; protect and inspect them before sharing.
API keys are not part of the explicit runtime binding. Restoring a receipt does not grant permission
to execute a new command, and a missing command/MCP receipt stops with `OUTCOME_UNKNOWN`.
Recovery excludes runtime directories and is not a rollback or distributed transaction system.

Frozen artifact checks and the evaluation Java harnesses are correctness checks for cooperative
fixtures, not hostile-code sandboxes. Model text, tool output, compressed summaries, usage data,
and historical acceptance receipts cannot independently authorize work or prove current task success.
