# Design documents

- [Accepted verified-email activation design](account-lifecycle/ADR-0021-verified-email-activation.md) records #300/#335's signup, operator mail delivery, existing-owner access and rollout contracts. Implementation starts in #336; accepted design is not delivered mail runtime.
- [AI and agent architecture](ai-and-agents.md) describes the proposed trust boundaries and future capabilities. The implemented optional explanation has its own [runtime/API guide](../api/policy-explanations.md). Policy help's [success test](ai/policy-help-success-test.md) sets out how the rules suggestion is judged useful (ADR-0039 §4). [Which AI features to add next](ai/next-features.md) is a ranked list. The owner chose the first, the breach helper (D45), and accepted the design of the second, [fix refused rules](../architecture/decisions/ADR-0046-fix-refused-rules.md) (D47); the rest is a proposal.
- Accepted M1 design contracts: [AI egress](../architecture/decisions/ADR-0019-ai-egress-boundaries.md), [agent trust](../architecture/decisions/ADR-0020-agent-trust-boundaries.md), and the [standards spike](ai-agent/STANDARDS_SPIKE.md). The maintainer approved the contracts in #327; the standards record is research, and later capabilities remain unimplemented and disabled.
- [Homepage and account overview](home-overview/DESIGN.md) records the reviewed design and links to its synthetic prototype. The [Manager guide](../manager/README.md) documents the current application.
- [Idea catalog](ideas/CATALOG.md) and [idea format](ideas/FORMAT.md) support product exploration. Release scope and sequencing are tracked in the [canonical roadmap](../contributing/project/roadmap.md).

- [Browser transport reassessment](browser-transport/ADR_0007_REASSESSMENT.md) proposes an opt-in same-origin cookie/CSRF migration; the [H1 evidence matrix](browser-transport/H1_HEADERS.md) separates delivered headers from remaining gates. ADR-0007 remains unchanged.

- [Detailed browser cookie/CSRF runtime contract](browser-transport/COOKIE_RUNTIME_CONTRACT.md) is the proposed #352 continuation after accepted provenance #349/#351. It specifies bounded state, explicit issuance/transport handling and the HTTPS/switch/rollback evidence needed before enabling the feature.

- [Sign-in availability](login-availability/DESIGN.md) proposes pair-keyed sign-in failure budgets that keep today's account-wide limit for unknown networks, with a known-client exception, and reserved authenticated password-work capacity (#395, review E2/E7). Proposed only; implementation is a separate security-sensitive PR.
