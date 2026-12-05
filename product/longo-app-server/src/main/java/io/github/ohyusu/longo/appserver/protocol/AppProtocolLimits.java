package io.github.ohyusu.longo.appserver.protocol;

/** Shared receive and retention bounds for the first-party App transport. */
public final class AppProtocolLimits {
    private AppProtocolLimits() {}

    /**
     * Maximum UTF-8 bytes in one JSONL frame.
     */
    public static final int MAX_FRAME_BYTES = 1_048_576;
    /**
     * Maximum decoded bytes returned by one artifact page.
     */
    public static final int MAX_ARTIFACT_PAGE_BYTES = 65_536;
    /**
     * Maximum changed paths returned by one diff page.
     */
    public static final int MAX_DIFF_ENTRIES = 256;
    /**
     * Maximum workspace reference candidates returned by one search.
     */
    public static final int MAX_WORKSPACE_REFERENCE_RESULTS = 100;
    /**
     * Maximum Agent Skill candidates returned by one catalog search.
     */
    public static final int MAX_SKILL_RESULTS = 100;
    /**
     * Maximum explicit Agent Skills activated by one Product prompt.
     */
    public static final int MAX_ACTIVE_SKILLS = 8;
    /**
     * Maximum aggregate Skill instruction bytes materialized into one Step.
     */
    public static final int MAX_SKILL_CONTEXT_BYTES = 2 * 1_024 * 1_024;
    /**
     * Maximum UTF-8 bytes returned by one workspace file preview.
     */
    public static final int MAX_WORKSPACE_PREVIEW_BYTES = 256 * 1_024;
    /**
     * Maximum lines returned by one workspace file preview.
     */
    public static final int MAX_WORKSPACE_PREVIEW_LINES = 1_000;
    /**
     * Maximum bytes retained in one user-staged Product artifact.
     */
    public static final int MAX_PRODUCT_ARTIFACT_BYTES = 16 * 1_024 * 1_024;
    /**
     * Maximum decoded bytes accepted by one Product artifact upload chunk.
     */
    public static final int MAX_PRODUCT_ARTIFACT_CHUNK_BYTES = 256 * 1_024;
    /**
     * Maximum decoded bytes returned by one Product artifact page.
     */
    public static final int MAX_PRODUCT_ARTIFACT_PAGE_BYTES = 64 * 1_024;
    /**
     * Maximum aggregate Product artifact bytes materialized into one text Step.
     */
    public static final int MAX_PRODUCT_ARTIFACT_CONTEXT_BYTES = 2 * 1_024 * 1_024;
    /**
     * Maximum persisted sessions returned by one project-scoped list.
     */
    public static final int MAX_SESSION_LIST_ENTRIES = 100;
    /**
     * Maximum persisted task packages represented by one local Product Host.
     */
    public static final int MAX_SESSION_CATALOG_ENTRIES = 20_000;
    /**
     * Maximum characters in one Host-issued opaque task-directory cursor.
     */
    public static final int MAX_SESSION_LIST_CURSOR_CHARACTERS = 512;
    /**
     * Maximum local projects returned by one Product navigation read.
     */
    public static final int MAX_PROJECT_LIST_ENTRIES = 32;
    /**
     * Maximum recent task summaries embedded for each listed project.
     */
    public static final int MAX_PROJECT_SESSION_ENTRIES = 12;
    /**
     * Maximum parent-closed summaries returned by one Session family read.
     */
    public static final int MAX_SESSION_LINEAGE_ENTRIES = 512;
    /**
     * Maximum visible items returned by one Session transcript page.
     */
    public static final int MAX_SESSION_TRANSCRIPT_ITEMS = 512;
    /**
     * Maximum compact Product events returned by one active-Run snapshot page.
     */
    public static final int MAX_RUNTIME_SNAPSHOT_EVENTS = 128;
    /**
     * Maximum retained inputs returned for one Session.
     */
    public static final int MAX_SESSION_INPUT_ITEMS = 1_024;
    /**
     * Maximum Tool identities carried by one recovered Session item.
     */
    public static final int MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_ITEM = 64;
    /**
     * Maximum Tool identities carried by one recovered Session page.
     */
    public static final int MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_PAGE = 512;
    public static final int MAX_SESSION_TRANSCRIPT_TOOL_ARGUMENT_BYTES = 16 * 1_024;
    /**
     * Maximum UTF-8 bytes in one visible Session transcript item.
     */
    public static final int MAX_SESSION_TRANSCRIPT_ITEM_BYTES = 32 * 1_024;
    /**
     * Maximum visible UTF-8 content bytes in one transcript page.
     */
    public static final int MAX_SESSION_TRANSCRIPT_PAGE_BYTES = 256 * 1_024;
    /**
     * Maximum terminal run summaries returned by one Session evidence page.
     */
    public static final int MAX_SESSION_RUN_EVIDENCE_ITEMS = 128;
    /**
     * Maximum exact changed paths in one Product-owned Git handoff.
     */
    public static final int MAX_GIT_DELIVERY_FILES = 256;
    /**
     * Maximum active Runtime-process grants listed for one logical Session.
     */
    public static final int MAX_SESSION_APPROVAL_GRANTS = 128;
    public static final int MAX_ACTIVE_RUNS = 8;
    public static final int MAX_PROCESS_RUNS = 256;
    public static final int MAX_TERMINAL_SESSIONS = 4;
    public static final int MAX_TERMINAL_READ_CHARACTERS = 65_536;
    public static final int MAX_TERMINAL_WRITE_CHARACTERS = 65_536;
    public static final int MAX_TERMINAL_RETAINED_CHARACTERS = 1_048_576;

}
