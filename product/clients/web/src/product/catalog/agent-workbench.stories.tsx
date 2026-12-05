import type {
  ApprovalRow,
  ChangeFileView,
  QuestionRow,
  SessionView,
  TimelineRow,
  VerificationView,
} from "@ohyusu/longo-app-client/projection";
import type { Meta, StoryObj } from "@storybook/react-vite";
import { AttentionDock } from "@/product/approval/attention-dock";
import { QuestionDock } from "@/product/interaction/question-dock";
import { useProductI18n, type ProductLocale } from "@/product/i18n/product-i18n";
import { TaskCompletionCard } from "@/product/review/task-completion-card";
import { TimelineRowView } from "@/product/timeline/timeline-row-view";

const occurredAt = "2026-08-23T09:30:00Z";
const base = { sessionId: "session_catalog", runId: "run_catalog", occurredAt } as const;

// Story-only copy follows the Product locale authority but stays out of the
// production translation bundle. The catalog is a development surface, not a
// second application or a reason to make the shipped Renderer heavier.
const catalogMessages = {
  "catalog.title": { zh: "产品状态参考", en: "Product state reference" },
  "catalog.description": { zh: "内部组件目录，不代表应用布局。每个状态都复用正式产品组件与交互语义。", en: "Internal component catalog, not the application layout. Every state reuses production components and interaction semantics." },
  "catalog.timelineStates": { zh: "时间线 · 正常、运行、失败、未知与恢复", en: "Timeline · normal, active, failure, unknown, and recovery" },
  "catalog.pendingInteractions": { zh: "待处理交互始终可见", en: "Pending interactions remain visible" },
  "catalog.deliveryReadiness": { zh: "下一步 · 验证改动", en: "Next · verify changes" },
  "catalog.prompt": { zh: "修复订单重复提交，并补齐回归测试。", en: "Fix duplicate order submission and add regression coverage." },
  "catalog.assistant": { zh: "正在定位幂等校验与事务边界，接下来会先运行**最小相关测试集**。", en: "I’m locating the idempotency check and transaction boundary, then I’ll run the **smallest relevant test set**." },
  "catalog.exploring": { zh: "探索代码库", en: "Exploring codebase" },
  "catalog.read": { zh: "读取", en: "Read" },
  "catalog.search": { zh: "搜索", en: "Search" },
  "catalog.lineRange": { zh: "第 84–176 行", en: "lines 84–176" },
  "catalog.matches": { zh: "18 处匹配 · 7 个文件", en: "18 matches · 7 files" },
  "catalog.lines": { zh: "93 行", en: "93 lines" },
  "catalog.files": { zh: "7 个文件", en: "7 files" },
  "catalog.testSummary": { zh: "17 项通过 · 1 项失败", en: "17 passed · 1 failed" },
  "catalog.targetedTests": { zh: "针对性测试", en: "Targeted tests" },
  "catalog.testFailure": { zh: "OrderServiceTest.shouldRejectDuplicateOrder 未通过", en: "OrderServiceTest.shouldRejectDuplicateOrder failed" },
  "catalog.unknownTitle": { zh: "远端操作结果未知", en: "Remote operation outcome unknown" },
  "catalog.unknownDescription": { zh: "请求已发出，但确认信息丢失。不会盲目重试。", en: "The request was dispatched, but confirmation was lost. It will not retry blindly." },
  "catalog.unknownDiagnostic": { zh: "请求发出后、收到远端回执前连接已关闭。", en: "The connection closed after dispatch and before a remote receipt was observed." },
  "catalog.recoveryTitle": { zh: "可以安全恢复", en: "Safe recovery available" },
  "catalog.recoveryDescription": { zh: "选择下一步前，先确认当前项目和远端操作结果。", en: "Review the current project and remote operation outcome before choosing the next action." },
  "catalog.approvalTitle": { zh: "运行本地命令", en: "Run a local command" },
  "catalog.approvalSummary": { zh: "运行 OrderService 针对性测试", en: "Run targeted OrderService tests" },
  "catalog.question": { zh: "重复请求应返回已有订单，还是返回冲突错误？", en: "Should a duplicate request return the existing order or a conflict?" },
  "catalog.questionExisting": { zh: "返回已有订单", en: "Return the existing order" },
  "catalog.questionConflict": { zh: "返回 409 冲突", en: "Return a 409 conflict" },
  "catalog.sessionTitle": { zh: "修复订单重复提交", en: "Fix duplicate order submission" },
  "catalog.staleChecks": { zh: "最新代码修改前，17 项针对性测试已通过", en: "17 targeted tests passed before the latest code change" },
} as const;

type CatalogMessageKey = keyof typeof catalogMessages;
type CatalogTranslate = (key: CatalogMessageKey) => string;

function createCatalogTranslate(locale: ProductLocale): CatalogTranslate {
  return (key) => locale === "zh-CN" ? catalogMessages[key].zh : catalogMessages[key].en;
}

function createTimelineRows(t: CatalogTranslate): readonly TimelineRow[] {
  return [
    {
      ...base,
      id: "prompt",
      kind: "user-prompt",
      text: t("catalog.prompt"),
    },
    {
      ...base,
      id: "assistant-live",
      kind: "assistant",
      phase: "commentary",
      markdown: t("catalog.assistant"),
      streaming: true,
    },
    {
      ...base,
      id: "explore",
      kind: "work-group",
      label: t("catalog.exploring"),
      status: "complete",
      operations: [
        {
          id: "read-1",
          kind: "read",
          label: t("catalog.read"),
          primaryPath: "src/main/java/OrderService.java",
          summary: t("catalog.lineRange"),
          status: "success",
          smallFacts: [t("catalog.lines")],
          artifactRefs: [],
        },
        {
          id: "search-1",
          kind: "search",
          label: t("catalog.search"),
          primaryPath: "createOrder",
          summary: t("catalog.matches"),
          status: "success",
          smallFacts: [t("catalog.files")],
          artifactRefs: [],
        },
      ],
    },
    {
      ...base,
      id: "change",
      kind: "change",
      changeSetId: "changes_catalog",
      files: 3,
      additions: 42,
      deletions: 11,
      paths: [
        "src/main/java/OrderService.java",
        "src/test/java/OrderServiceTest.java",
        "docs/order-idempotency.md",
      ],
      status: "applied",
    },
    {
      ...base,
      id: "command-failed",
      kind: "command",
      command: "./mvnw -q -Dtest=OrderServiceTest test",
      status: "failed",
      durationMs: 4_812,
      exitCode: 1,
      summary: t("catalog.testSummary"),
      artifacts: [],
    },
    {
      ...base,
      id: "verification-failed",
      kind: "verification",
      label: t("catalog.targetedTests"),
      status: "failed",
      summary: t("catalog.testFailure"),
      artifactRefs: [],
    },
    {
      ...base,
      id: "unknown",
      kind: "unknown",
      title: t("catalog.unknownTitle"),
      explanation: t("catalog.unknownDescription"),
      diagnosticCode: "REMOTE_CONFIRMATION_LOST",
      diagnostic: t("catalog.unknownDiagnostic"),
      evidence: [],
      reconcileAvailable: true,
    },
    {
      ...base,
      id: "recovery",
      kind: "recovery",
      title: t("catalog.recoveryTitle"),
      summary: t("catalog.recoveryDescription"),
      status: "available",
      prepareAvailable: true,
    },
  ];
}

function createApproval(t: CatalogTranslate): ApprovalRow {
  return {
    ...base,
    id: "approval",
    kind: "approval",
    approvalId: "approval_catalog",
    toolCallId: "tool_call_catalog",
    toolName: "run_command",
    title: t("catalog.approvalTitle"),
    command: "./mvnw -q -Dtest=OrderServiceTest test",
    effect: "LOCAL_COMMAND",
    scope: "workspace",
    expiresAt: "2026-08-23T09:35:00Z",
    argumentsSha256: "a".repeat(64),
    summary: t("catalog.approvalSummary"),
    targets: ["./mvnw", "OrderServiceTest"],
    cautions: [],
    presentation: {
      kind: "run-command",
      argumentsBytes: 78,
      affectedFiles: 0,
      testFiles: 0,
      hiddenFiles: 0,
    },
    status: "pending",
    executionStatus: "waiting",
  };
}

function createQuestions(t: CatalogTranslate): readonly QuestionRow[] {
  return [{
    ...base,
    id: "question",
    kind: "question",
    interactionId: "interaction_catalog",
    question: t("catalog.question"),
    options: [t("catalog.questionExisting"), t("catalog.questionConflict")],
    allowFreeText: true,
    expiresAt: "2026-08-23T09:40:00Z",
    status: "pending",
  }];
}

function createSession(t: CatalogTranslate): SessionView {
  return {
    id: "session_catalog",
    title: t("catalog.sessionTitle"),
    executionEnvironment: "local",
    repository: "/workspace/commerce-service",
    branch: "fix/order-idempotency",
    updatedAt: occurredAt,
    phase: "completed",
    provider: "deepseek",
    model: "deepseek-flash",
    reasoningEffort: "high",
    continuation: "NORMAL",
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome: "changes-ready",
    workThreadState: "ready-for-review",
  };
}

const changes: readonly ChangeFileView[] = [
  {
    path: "src/main/java/OrderService.java",
    runId: "run_catalog",
    additions: 28,
    deletions: 7,
    patch: "",
    digest: "digest-order-service",
    patchDigest: "patch-digest-order-service",
  },
  {
    path: "src/test/java/OrderServiceTest.java",
    runId: "run_catalog",
    additions: 14,
    deletions: 4,
    patch: "",
    digest: "digest-order-test",
    patchDigest: "patch-digest-order-test",
  },
];

function createStaleVerification(t: CatalogTranslate): VerificationView {
  return {
    status: "passed",
    summary: t("catalog.staleChecks"),
    required: true,
    relation: "STALE",
    kind: "TARGETED_TESTS",
    commandDigest: "command-digest",
    workspaceDigest: "workspace-before-change",
    currentWorkspaceDigest: "workspace-current",
    scopeComplete: true,
    evidenceComplete: true,
    artifacts: [],
    attempts: [],
  };
}

function CatalogSection({ title, children }: { readonly title: string; readonly children: React.ReactNode }) {
  return (
    <section className="border-t border-[var(--border)]/70 py-8">
      <h2 className="mb-5 mt-0 text-xs font-semibold tracking-[0.04em] text-[var(--muted-foreground)]">{title}</h2>
      {children}
    </section>
  );
}

function AgentWorkbenchCatalog() {
  const { locale, t } = useProductI18n();
  const catalogT = createCatalogTranslate(locale);
  const timelineRows = createTimelineRows(catalogT);
  const approval = createApproval(catalogT);
  const questions = createQuestions(catalogT);
  const session = createSession(catalogT);
  const staleVerification = createStaleVerification(catalogT);
  return (
    <main className="mx-auto w-full text-[var(--foreground)]" style={{ maxWidth: "55rem" }}>
      <header className="pb-8 pt-3">
        <p className="mb-2 text-xs font-medium text-[var(--primary)]">{t("product.name")}</p>
        <h1 className="m-0 font-semibold tracking-[-0.025em]" style={{ fontSize: "1.5rem" }}>{catalogT("catalog.title")}</h1>
        <p className="mb-0 mt-2 max-w-2xl text-sm leading-6 text-[var(--muted-foreground)]">{catalogT("catalog.description")}</p>
      </header>
      <CatalogSection title={catalogT("catalog.timelineStates")}>
        <div className="grid gap-3 rounded-xl border border-[var(--border)]/70 bg-[var(--background)] px-4 py-3">
          {timelineRows.map((row) => (
            <TimelineRowView key={row.id} row={row} />
          ))}
        </div>
      </CatalogSection>
      <CatalogSection title={catalogT("catalog.pendingInteractions")}>
        <div className="grid gap-4 overflow-hidden rounded-xl border border-[var(--border)]/70 bg-[var(--background)] py-3">
          <AttentionDock
            approvals={[approval]}
            pendingDecision={undefined}
            onApprove={() => undefined}
            onDeny={async () => true}
          />
          <QuestionDock
            questions={questions}
            submittingInteractionId=""
            onAnswer={() => undefined}
          />
        </div>
      </CatalogSection>
      <CatalogSection title={catalogT("catalog.deliveryReadiness")}>
        <div className="overflow-hidden rounded-xl border border-[var(--border)]/70 bg-[var(--background)]">
          <TaskCompletionCard
            session={session}
            changes={changes}
            verification={staleVerification}
            onOpenChanges={() => undefined}
            onOpenChecks={() => undefined}
          />
        </div>
      </CatalogSection>
    </main>
  );
}

const meta = {
  title: "Product/Agent Workbench/State Catalog",
  component: AgentWorkbenchCatalog,
  parameters: { layout: "fullscreen" },
  decorators: [
    (Story) => (
      <div className="min-h-screen bg-[var(--background)] p-5 sm:p-8">
        <Story />
      </div>
    ),
  ],
} satisfies Meta<typeof AgentWorkbenchCatalog>;

export default meta;
type Story = StoryObj<typeof meta>;

export const CriticalProductStates: Story = {};
