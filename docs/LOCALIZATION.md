# Documentation and localization

English | [简体中文](LOCALIZATION.zh.md)

Longo maintains English and Simplified Chinese editions in the source repository. English is the default for new documentation. A technical correction belongs to the same change in both editions; the actual implementation, tests and versioned contracts remain the authority.

## File layout

Use a sibling pair: `NAME.md` for English and `NAME.zh.md` for Simplified Chinese. This includes the root README, guides, architecture, references and published module or example instructions. Keep existing relative paths and do not duplicate source examples, schemas, generated API inventories or third-party license notices. A Chinese edition may link directly to a shared source file.

Each pair has reciprocal language links immediately after its title:

- English: `English | [简体中文](LOCALIZATION.zh.md)`
- Chinese: `[English](LOCALIZATION.md) | 简体中文`

The documentation indexes link to the matching language when available. If a page is still single-language, label its available language instead of presenting a placeholder or an untranslated page as a translation.

## Writing and reviewing

- Translate the full meaning, including prerequisites, limits, failure semantics, version qualification and negative guarantees. Avoid literal translation where it obscures technical meaning.
- Preserve public API identifiers, Maven coordinates, file paths, environment variables, commands, code fences, wire fields, enum values, sample output and numerical thresholds.
- Prefer relative links to the same-language page. For headings translated differently, link to the target language's actual anchor or link to the document itself.
- Keep one fact source: source code, tested contracts and checked-in schemas. Neither language edition may make stronger claims than the implementation.
- Use the terminology below consistently. Preserve capitalized identifiers in API and protocol contexts.

| English | Simplified Chinese |
|---|---|
| Agent | Agent / 智能体 |
| Kernel | 内核 |
| Harness | Harness（运行编排层） |
| Session | 会话 |
| Turn | 轮次 |
| Step | 步骤 |
| Provider | 模型提供方（Provider） |
| Host | 宿主（Host） |
| Capability | 能力 |
| Governance | 治理 |
| Durable execution | 持久执行 |
| Managed application | 托管应用 |
| Effect | 效果（Effect） |
| Admission | 准入 |
| Dispatch | 派发 |
| Reconciliation | 核验 |
| Authority | 权威归属 / 权限（按上下文） |
| Evidence | 证据 |
| Unknown outcome | 结果未知（`UNKNOWN`） |
| Developer Preview | 开发者预览版 |

## Verification and synchronization

Run the existing link and terminology verifier and the localization verifier:

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py --report
```

The localization manifest records the exact reviewed content of each pair and lists legacy single-language pages. The verifier rejects missing/unregistered documents, absent language links, changed fenced examples and edits to a recorded pair that have not been acknowledged. After reviewing both versions together, record only the pair you reviewed:

```bash
python3 scripts/verify-documentation-localization.py --record docs/architecture/README.md
python3 scripts/verify-documentation-localization.py
```

Recording digests does not prove translation accuracy. Reviewers must compare the technical meaning against current source and tests. Do not record a pair solely to make CI pass.

For a complete bilingual release check:

```bash
python3 scripts/verify-documentation-localization.py --require-complete
```

The command fails while any legacy single-language page remains. New maintained documentation must have both editions; the legacy inventory is not an exemption for new content. CI validates recorded pairs and the existing inventory on each change. Do not expand the legacy inventory to avoid translation.

Third-party notices, machine-readable schemas, generated API inventories, test fixtures, executable skill instructions and repository templates are not translated as independent public documentation. Translate explanations surrounding them, not the underlying inputs.
