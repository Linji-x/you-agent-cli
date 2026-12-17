# Provenance and independent implementation

The Java runtime, application interface and evaluation harness are implemented here.
Eight reduced behavioral cases draw on documented public faults in Defects4J.
The source mapping and limits are in [the repair experiment](docs/repair-eval.md).
Model-generated expressions are retained as evaluation evidence. No upstream worktrees,
upstream test suites or model weights are bundled.

The repository does not incorporate source code, prompts, tests,
documentation, images, paid tutorial materials, company code, company data, or
internal documents unless they are original to this project or distributed
under a compatible license with attribution.

The technical design uses public, generally available concepts and
specifications for terminal coding agents, ReAct-style tool use, JSON Schema,
OpenAI-compatible function calling, and the Model Context Protocol.

References:

- ReAct: https://arxiv.org/abs/2210.03629
- Model Context Protocol: https://modelcontextprotocol.io/specification/

Third-party dependencies and their licenses are documented in
THIRD_PARTY_NOTICES.md. No affiliation or endorsement by unrelated projects or
vendors is claimed.
