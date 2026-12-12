# Documentation and localization

English | [简体中文](LOCALIZATION.zh.md)

Longo maintains English and Simplified Chinese documentation in the repository. New pages use English by default. When a technical detail changes, update both editions in the same pull request. Check the implementation, tests and versioned contracts before changing a documented guarantee.

## File layout

Use a sibling pair: `NAME.md` for English and `NAME.zh.md` for Simplified Chinese. This includes the root README, guides, architecture, references and published module or example instructions. Keep existing relative paths and do not duplicate source examples, schemas, generated API inventories or third-party license notices. A Chinese edition may link directly to a shared source file.

Each pair has reciprocal language links immediately after its title:

- English: `English | [简体中文](LOCALIZATION.zh.md)`
- Chinese: `[English](LOCALIZATION.md) | 简体中文`

The documentation indexes and links between paired pages use the matching language, including GitHub main-branch links in standalone packages. Link to the translated heading anchor, or to the page itself. Every maintained page must also be reachable from its language’s root README using relative links so the checkout remains navigable without switching versions. Do not use untranslated placeholders.

## Writing and reviewing

Write for the reader's task, not the history of the implementation. A tutorial should help someone finish a working example; a guide should explain how to perform an operation; a reference should state the exact behavior, limits and errors; an architecture page should explain decisions and their trade-offs.

- Start with what the reader can do. Give prerequisites, an executable example, the expected result and the next step where appropriate.
- Use direct sentences and familiar words. Explain a project-specific term on first use; retain exact API names in code. Avoid slogans, internal milestone labels and repeated claims about what a test does not prove.
- Explain restrictions where they change a reader's decision. For example, tell the caller to look up an uncertain write using its original key before retrying. Keep security, compatibility and recovery guarantees explicit; do not remove a warning just to shorten a page.
- Write natural Chinese and English independently. Preserve the full technical meaning, including prerequisites, limits, failure behavior and supported versions, rather than matching the original sentence structure.
- Preserve public API identifiers, Maven coordinates, file paths, environment variables, commands, code fences, wire fields, enum values, sample output and numerical thresholds.
- Prefer relative links to the same-language page. For headings translated differently, link to the target language's actual anchor or link to the document itself.
- Keep one fact source: source code, tested contracts and checked-in schemas. Neither language edition may make stronger claims than the implementation.
- Use the terminology below consistently. Capitalization in ordinary prose follows the language; API and protocol identifiers retain their exact spelling.

| English | Simplified Chinese |
|---|---|
| Agent | Agent（智能体） |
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
| Effect | Effect（外部操作或其执行记录，按上下文） |
| Admission | 准入 |
| Dispatch | 派发 |
| Reconciliation | 核验 |
| Authority | 权限；或负责决定和保存事实的组件（按上下文） |
| Evidence | 证据 |
| Unknown outcome | 结果未知（`UNKNOWN`） |
| Developer Preview | 开发者预览版 |

## Verification and synchronization

Run the existing link and terminology verifier and the localization verifier:

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py --report
```

The localization manifest records a digest of each reviewed edition. The verifier requires full bilingual coverage, reciprocal language links, matching section structure and fenced examples, same-language page links with valid heading anchors, a navigation path from each language's root README to every maintained page, and acknowledged edits to recorded pairs. After reviewing both versions together, record only the pair you reviewed:

```bash
python3 scripts/verify-documentation-localization.py --record docs/architecture/README.md
python3 scripts/verify-documentation-localization.py
```

A matching digest only shows that the reviewed text has not changed. Before recording a pair, compare both editions with the relevant code, tests and contracts. Run the examples when the change affects their instructions. The [first-model tutorial](guides/FIRST_MODEL.md) has an executable regression check in CI: it compiles the exact Maven and Java examples and runs against an owned loopback fixture, including a truncated response. Run `python3 scripts/verify-first-model-guide.py` locally after changing that tutorial (JDK 17+, Maven; use `--offline` with a prepared cache).

For a complete bilingual release check:

```bash
python3 scripts/verify-documentation-localization.py --require-complete
```

Full coverage is required by default, in CI and in the source-release preflight. Source packaging repeats both documentation checks against the extracted archive. The legacy inventory must remain empty; new maintained documentation must have both editions. Update both pages and record their digests in the same change.

Keep third-party notices, machine-readable schemas, generated API inventories, test fixtures, executable skill instructions and repository templates as shared inputs. Translate the surrounding explanations.
