# Small paired real-task evaluation

## Run and provenance

Configure your own provider privately, then run `--eval 3` (1–10 repetitions; default 1).
Both strategies handle all six tasks from `eval/online/tasks.json` in fresh temporary workspaces.
Repeated runs alternate which arm starts first. A shared per-attempt budget counts actual provider
requests, including the DAG planner and all workers; there are no free planner calls. Local code
indexing is identical in both arms and does not call an optional remote embedding provider.

Reports under ignored `eval/results/online-latest.{json,md}` distinguish `live_model` from
`deterministic_test`, identify strategy and repetition, record individual verdicts and verifier
evidence, and include runtime/source provenance. Offline injected-client tests never write a
live-model report. Publish a real run only after reviewing it for private data and retaining its
source revision, configuration without keys, task/fixture checksums and raw per-attempt results.

## Independent grading

Successful model stopping is a separate field. Dynamic plan nodes are unverified; final acceptance
comes from the task verifier, not `report.succeeded()` or a statement in the answer. Command tasks
also bind exact source-mode argv to successful tool results; recovery requires a recorded compiler
error followed by success. Those traces prove required execution steps but do not replace independent
artifact acceptance. Artifact checks use exact values rather than
substrings. Command and Java-repair tasks compile and execute externally frozen harnesses, reject
compiler/runtime failures, and bind the checked source to the recorded workspace snapshot.

The manifest checks allowed writes and frozen inputs, including directory entries. Missing,
unexpected, redirected or symbolic-link entries fail. Java test sources and build products remain
outside the candidate write scope; fixed completion protocols prevent accepting canned success
strings. These checks target cooperative fixtures, not hostile Java code with OS privileges.

## Consumption and comparison

`contextEstimateTokens` measures retained final history only. It is not total API consumption.
`MeteredLlmClient` counts every permitted planner/worker request and sums optional provider-reported
input/output/total tokens. Missing values stay null; the report records per-field call coverage and
failed requests. Partial sums are lower coverage observations, not a complete cost estimate.
Providers that omit streaming usage require an explicitly supported provider-specific option
before accurate price comparisons; this project does not assume all compatible APIs accept one.

Compare acceptance by strategy and paired task, then inspect discordant attempts, request counts
and end-to-end duration. One repetition is a smoke test. Six synthetic tasks with repeated samples
do not establish broad software-engineering quality, statistical superiority, or production cost.
If a change only helps one fixture, add unseen tasks before claiming a general improvement.

## TypeSafe decision

Current decision: defer integration. There is no published live-model baseline demonstrating a
routing/ranking bottleneck. The eight-query retrieval fixture is already tied at 1.0 for lexical
and Feature Hash baselines, so it cannot demonstrate a reranking gain.

TypeSafe Jev returns typed decisions (Choice, Score, Noul), rather than generating code or executing
tools. Candidate uses here are skill selection or relevance ranking over a fixed shortlist.
Keep execution permissions, recovery rules and final artifact checks deterministic. Its confidence
is an uncertainty signal, not authorization or independent evidence of completion. See the official
[coding-agent guidance](https://docs.typesafe.ai/introduction/coding-agents) and
[confidence documentation](https://docs.typesafe.ai/confidence).

Before adding a dependency, freeze one narrow decision, a deterministic fallback and an unseen
test set. Compare the existing baseline with the added call under equal budgets. Record routing
mistakes, missed tasks, end-to-end p50/p95 latency, total calls, usage coverage and actual price when
available. Adopt only if the observed benefit survives task variation and pays for the extra
network/cost/failure path; otherwise retain the simpler baseline. No TypeSafe API was called for
the runtime corrections or offline replays.
