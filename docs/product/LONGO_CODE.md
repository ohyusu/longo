# Longo Code: product and architecture

English | [简体中文](LONGO_CODE.zh.md)

Longo Code is a local-first workbench for software development tasks. Desktop, Browser and Terminal provide entry points for users; the Java Product Host owns actual agent execution, workspace permissions and delivery status.

## Workflow

Select a project, create a task, configure a model, observe execution and approval requests, review code changes, run checks and confirm delivery. A task can be reopened; execution recovery is constrained by the original session, runtime state, workspace ownership and permissions.

## Module responsibilities

| Module | Responsibility |
|---|---|
| Kernel / Harness | Model and tool loop, capability composition, sessions and budgets |
| Product Host | Business facts about projects, tasks, workspaces, execution, approval, recovery and delivery |
| App Server | Versioned protocol, typed intent, events and state projections |
| Web / Desktop | Shared interface; Desktop owns local processes and platform integration |
| Terminal | Command-line interaction through the same protocol |

Clients must not invent execution results, approval eligibility or Git delivery facts. See the [App Server protocol (Chinese)](../reference/APP_SERVER_PROTOCOL.zh.md), the [Product Host (Chinese)](../reference/PRODUCT_HOST.zh.md) and the [architecture contracts](../architecture/README.md).

## Workspaces and delivery

- Ordinary tasks use explicitly authorized workspaces. Isolated tasks create an exclusive linked worktree from committed HEAD without implicitly copying uncommitted files from the source worktree.
- Tool execution, Git mutations and delivery obey host permissions and explicit approval boundaries. Git push does not force-overwrite the remote by default.
- Unconfirmed external operations retain their original identity and uncertain state; do not blindly repeat them.
- Archiving a task is not permanent deletion. Worktree cleanup only targets resources confirmed to belong to that task.
- Change review uses the original workspace and bounded evidence. Terminal output is owned by the Host; closing a panel does not terminate the process.

## Workspace and data directories

Before switching between Desktop or Product Host instances that use the same workspace, recover unfinished tasks, back up the workspace and exit the original instance. Processes using different lock directories may independently acquire write access to the same workspace.

Desktop uses the Longo user data directory by default; an absolute path can be supplied with `--user-data-dir`. When running Product Host separately, set `LONGO_CONFIG_DIRECTORY`, `LONGO_SESSION_DIRECTORY` and `LONGO_PRODUCT_STATE_FILE` as needed. Back up private configuration and sessions before moving data, and verify projects, sessions, model configuration and workspace ownership against the copy. See the [Product Host documentation (Chinese)](../reference/PRODUCT_HOST.zh.md) for directory locations and permissions.

## Installation and security

See the [project README](../../README.md) for launch and build instructions. Model credentials are managed by the Host; clients do not own runtime secrets or authority. Secure storage and sandbox capabilities must be verified independently on each operating system. See the [threat model (Chinese)](../reference/THREAT_MODEL.zh.md).

Longo Code remains a Developer Preview. Source execution, model effectiveness, signed installers and production deployment qualification are distinct acceptance scopes. The current version does not promise arbitrary remote workspaces, every model/tool combination or automated production delivery. Distribution and platform support depend on actual verification; see the [release criteria](../reference/RELEASE_CRITERIA.md).
