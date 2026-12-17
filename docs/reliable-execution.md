# Reliable execution: exact scope

## Completion and acceptance

`AgentResult.loopCompleted()` means that the model returned nonempty final text without tools.
The deprecated `completed()` method is only a compatibility alias. Neither establishes that a
coding task was done. A dynamic plan records `COMPLETED_UNVERIFIED`; dependent workers may use
its observations, but their prompts identify model reports as unverified.

`FrozenPlanContract` binds a caller-owned objective and validated graph before work starts.
JSON schema version 1 supports nonempty `file_text_equals` checks with exact UTF-8 content.
It rejects unknown check types, duplicate keys/IDs, cycles, escaping paths, and empty acceptance.
`--plan-contract` validates that input before provider or MCP initialization and skips the model
planner. Workers still choose tool calls; they cannot replace the caller's acceptance rules.

A worker must stop normally and pass independent checks. Direct dependencies are checked again
before a downstream worker begins, and every previously accepted node is checked against the
final workspace after all workers stop. Altering/removing the original contract invalidates it.
This is acceptance of the declared predicates, not a transaction or a proof of no other edits.
Programmatic `FrozenPlanContract.of(...)` callbacks must be caller-owned, repeatable, and describe
conditions that remain true at final acceptance. Temporary intermediate state needs a different
contract and is not silently treated as final success.

## Durable single-task state

`--once` and each ordinary REPL input create a new local session. The returned ID locates an
ignored `.you-agent/sessions/<id>.json` snapshot. `--session <id>` inspects it;
`--resume <id>` preflights it before any provider request. A session already at a terminal loop
state returns its recorded result without a provider request. This remains an unverified result.

The journal binds the real workspace, original task, system prompt, sorted tool definitions,
non-key runtime parameters, original round budget, current assistant/tool batch and failure fuse.
Endpoint binding and the resolved MCP transport configuration use digests; credential values are
not stored as configuration fields. Changing MCP endpoints, argv, environment or headers (including
resolved environment placeholders) prevents resuming old pending calls under the new binding. The journal also
contains a full audit transcript separate from compacted model history. Prompts and tool outputs
may contain sensitive content; these files are local and unencrypted.

The process holds a per-session file lock. A model request consumes its round before dispatch.
The full response and pending calls are saved before tools run. A tool intent is saved before
dispatch; its result and updated source manifest are saved after execution in one atomic snapshot.
Checksums detect accidental corruption. They are not authentication against a malicious local
process. Atomic replacement covers the tested process-crash windows, not all power-loss/filesystem
failure modes.

## Recovery rules

The source manifest hashes regular files and records directories. It rejects symbolic links and
redirected paths. Fixed runtime/build roots `.git`, `.tools`, `.you-agent`, and `target` are excluded;
durable `write_file` calls cannot target those roots. Changes inside excluded roots are not covered
by source reconciliation. There is no rollback and no arbitrary file-system transaction.
Checkpoints scan the source tree and retain manifests for receipts, so IO and journal size grow
with workspace size and tool calls. The implemented examples target small workspaces, not large-repository throughput.

For an interrupted `write_file`, the journal predicts the complete manifest after replacement:

| Current source state | Behavior |
|---|---|
| Exactly the complete predicted AFTER state | Reconstruct one receipt; continue the saved batch without rewriting |
| Exactly the complete BEFORE state | Retry the deterministic replacement through the normal tool registry |
| Partial write, unrelated edit, missing files, links, or neither manifest | Persist `RECOVERY_REQUIRED`; stop before more model/tools |
| Unreceipted command, MCP, or other tool with effects | Persist `OUTCOME_UNKNOWN`; do not automatically replay |

A nonzero exit or timeout does not prove absence of effects. Failed effectful calls stop rather
than grant permission to retry. Ordinary pure local-read and proven pre-dispatch validation
failures can still feed the existing failure fuse. A saved historical receipt never establishes
current acceptance; frozen checks must be run again for the resulting workspace.

## Reproduction and limits

Run `--verification-demo` to reject an empty false completion claim and accept a real tool write
through the production frozen-plan path. Run `--recovery-demo` to halt child JVMs after intent,
after write effect and before receipt, and after receipt. Restart continues the same task ID,
remaining batch and original budget, then compiles Java 17 code with externally authored checks.
Additional command and MCP-name fixtures show a single effect followed by `OUTCOME_UNKNOWN`.
The MCP fixture is local; it makes no live server or remote-recovery claim.

The test clients are deterministic. The Java checks are cooperative-fixture correctness tests,
not hostile-code sandboxes. This scope excludes DAG/concurrent sessions, distributed exactly-once,
automatic remote reconciliation, rollback, runtime migration, and semantic model-quality claims.
