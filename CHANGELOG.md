# Changelog

All notable changes are documented here. The project follows semantic versioning after the initial independent release.

## [Unreleased]

The v0.2 integration is unreleased; `v0.1.0` is the latest published tag.

### Reliability corrections

- Introduce a loopback-only repair console, idempotent SQLite queue, cancellation, event replay and restart reconciliation.
- Publish two paired 7B runs, offline proposal replay and independent boundary audits for twelve Java predicate tasks.
- Restrict parallel DAG workers to built-in readers, correlate events by invocation and stop child processes on interruption.
- Update SQLite JDBC to 3.55.0.0 and limit inherited child environments.

- Separate normal model-loop completion from independently accepted tasks. Dynamic DAG nodes remain `COMPLETED_UNVERIFIED`; caller-frozen graphs require exact artifact checks, dependency preflight and final revalidation.
- Add durable single-ReAct-task sessions, bounded disk-effect reconciliation, explicit `RECOVERY_REQUIRED` / `OUTCOME_UNKNOWN`, and real child-process crash replays.
- Replace substring/tool-event online grading with exact artifacts, frozen Java compile/run checks, workspace manifests, paired ReAct/DAG attempts, shared call budgets, and explicit live/mock provenance.
- Report provider usage across all calls with per-field coverage; missing usage remains unknown. Compact old tool rounds in single-user tasks without promoting summaries to system instructions.
- Reject dangling symbolic-link write escapes and retain the main-branch Jackson 2.18.11 security update.

### Added in the v0.2 integration

- MCP server configuration, environment placeholders, lifecycle manager, status command, and end-to-end registration tests.
- Agent tools for code indexing, hybrid search, symbol lookup, and relation lookup.
- Optional OpenAI-compatible Embedding and deterministic Feature Hash fallback.
- DAG dependency-output context, explicit `parallelSafe`, exclusive-resource guards, and bounded parallel execution.
- Labeled code-retrieval evaluation and credential-gated online Agent evaluation.
- JaCoCo, Java 21 compatibility CI, Dependabot configuration, and tag-based release workflow.
- `ROADMAP.md` and a product-first README.

### Changed

- Renamed `HashEmbeddingModel` to `FeatureHashEmbeddingModel` to accurately describe its lexical baseline behavior.
- Standardized the 25 fixed experiments as the deterministic offline conformance benchmark.
- Context accounting now includes Tool Call names, arguments, IDs, and results.
- Chinese long-term-memory retrieval now includes explainable character N-grams.

### Fixed

- Repeated-failure termination now counts only consecutive identical failures.
- JSON Schema validation now recursively checks nested objects and array items.
- Command output is bounded while being read, and timeouts terminate parent and descendant processes.
- stdio MCP timeouts now abort the transport so a reader task cannot remain permanently blocked.
- MCP protocol negotiation rejects unsupported versions.

## [0.1.0] — 2026-08-22

- Initial independently designed Java 17 implementation with ReAct, basic DAG execution, explicit Memory, Java code indexing, MCP protocol primitives, offline Demo, 25 fixed experiments, CI, and MIT licensing.

[Unreleased]: https://github.com/Linji-x/you-agent-cli/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/Linji-x/you-agent-cli/releases/tag/v0.1.0
