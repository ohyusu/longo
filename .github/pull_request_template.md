## Problem and user outcome

Describe the concrete failure mode or user friction and the observable outcome this pull request delivers. Link the related issue or contract when applicable.

## Owner and boundaries

- Semantic owner:
- Why this layer owns the change:
- Authority or state added: none / explain
- Compatibility, dependency, package-size, and schema impact:

For a new or expanded semantic concept, explain admission under its owning contract:

- Kernel: Universal, Causal, Unliftable, Stable — [Kernel extension rule](../docs/architecture/KERNEL_CONTRACT.md#extension-rule).
- Harness Core: Runtime-wide, Protocol-neutral, Authority-stable, De-duplicating — [Harness admission rule](../docs/architecture/HARNESS_CONTRACT.md#admission-rule).
- Other owners, including Durable and Host: cite the owning contract and the correctness, recovery or resource-ownership evidence it requires.

For a local fix within an existing contract, concept admission may be `Not applicable`; identify the invariant being repaired or preserved. Owner, boundaries and verification remain required.

## Verification

List the exact commands and real product scenarios run. Distinguish deterministic fixtures, Browser Host, source Electron, packaged Electron, real Provider, and held-out evidence; do not use one as proof for another.

## Checklist

- [ ] The change has one semantic owner and does not create a second Agent loop, Session store, approval owner, or recovery authority.
- [ ] User-visible behavior has a focused regression test and, when relevant, shared Browser/Desktop acceptance.
- [ ] Documentation and claims match the evidence actually gathered.
- [ ] Generated output, credentials, prompts, Tool arguments, model transcripts, workspace paths, and Session data are not included.
- [ ] The changelog is updated, or this pull request explains why no entry is needed.
