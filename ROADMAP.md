# Roadmap

Roadmap items describe intended work, not shipped behavior. The README and tests are authoritative for the current release.

## v0.2 — interview-ready runtime integration

- [x] Load `.you-agent/mcp.json`, negotiate MCP, register remote tools, expose status, and close transports.
- [x] Register JavaParser/SQLite retrieval as four ReAct tools.
- [x] Add optional OpenAI-compatible Embedding with an offline Feature Hash fallback.
- [x] Propagate direct dependency outputs and add conservative, resource-aware DAG parallelism.
- [x] Harden recursive schemas, failure tracking, context accounting, bounded command output, and process-tree timeout.
- [x] Add deterministic retrieval metrics and a credential-gated online Agent evaluation harness.
- [x] Add Java 17/21 CI, JaCoCo, dependency updates, secret scanning, and a tag release workflow.

## Next

### Repair evaluation

- [x] Publish two controlled decoding runs, a paired feedback comparison, replayable candidates and post-hoc boundary audits.
- [x] Provide a local Java task service with idempotent admission, persisted transitions and resumable SSE.
- [ ] Freeze new unseen task families before testing any next policy. Report results separately from guard-v1.
- [ ] Evaluate typed routing only after a concrete semantic decision and a measurable baseline exist.

### Runtime safety

- [ ] Optional container/VM execution backend with network and filesystem policies.
- [ ] Human approval policies for destructive file changes, commands, and external MCP tools.
- [x] Durable single-ReAct-task snapshots and conservative write reconciliation, with process-crash replay.
- [ ] Explicit rollback, DAG recovery, remote reconciliation, and migration of persisted sessions across runtime versions.

### MCP

- [ ] OAuth authorization flows and credential-store integration.
- [ ] Resources, prompts, sampling, pagination, and progress notifications.
- [ ] Supervised server restart, session recovery, and health backoff.

### Retrieval

- [ ] Incremental file hashing instead of full index rebuilds.
- [ ] Multi-language chunkers and repository-scale approximate vector search.
- [ ] Larger public labeled datasets and model-based embedding comparisons.

### Evaluation and UX

- [ ] Expand the online suite across multiple providers and publish only real, reproducible runs.
- [x] Provider usage accounting across planner/worker calls, with explicit missing-count coverage.
- [ ] Provider-specific price conversion and published repeated live-model results.
- [ ] Consider TypeSafe routing/ranking only after a measured bottleneck and held-out comparison justify it.
- [ ] Rich terminal rendering while preserving a plain, scriptable mode.
