# Longo Code: product and architecture

English | [简体中文](LONGO_CODE.zh.md)

Longo Code is a local-first workbench for software development tasks. Desktop, Browser and Terminal provide entry points for users; the Java Product Host owns actual agent execution, workspace permissions and delivery status.

## Workflow

Select a project and model, then create a task. Review operations that require approval, inspect the code changes, run checks, and decide whether to deliver the result. You can reopen a task; resuming execution depends on the original session, runtime state, workspace ownership and current permissions.

## Module responsibilities

| Module | Responsibility |
|---|---|
| Kernel / Harness | Model and tool loop, capability composition, sessions and budgets |
| Product Host | Business facts about projects, tasks, workspaces, execution, approval, recovery and delivery |
| App Server | Versioned protocol, typed intent, events and state projections |
| Web / Desktop | Shared interface; Desktop owns local processes and platform integration |
| Terminal | Command-line interaction through the same protocol |

Clients obtain execution results, approval status and Git delivery results from the Java Host. See the [App Server protocol](../reference/APP_SERVER_PROTOCOL.md), the [Product Host](../reference/PRODUCT_HOST.md) and the [architecture contracts](../architecture/README.md).

## Workspaces and delivery

- Ordinary tasks use explicitly authorized workspaces. Isolated tasks create an exclusive linked worktree from committed HEAD without implicitly copying uncommitted files from the source worktree.
- Tool execution, Git mutations and delivery obey host permissions and explicit approval boundaries. Git push does not force-overwrite the remote by default.
- Unconfirmed external operations retain their original identity and uncertain state; do not blindly repeat them.
- Archiving a task is not permanent deletion. Worktree cleanup only targets resources confirmed to belong to that task.
- Change review uses the original workspace and bounded evidence. Terminal output is owned by the Host; closing a panel does not terminate the process.

## Workspace and data directories

Before switching between Desktop or Product Host instances that use the same workspace, recover unfinished tasks, back up the workspace and exit the original instance. Processes using different lock directories may independently acquire write access to the same workspace.

Desktop uses the Longo user data directory by default; an absolute path can be supplied with `--user-data-dir`. When running Product Host separately, set `LONGO_CONFIG_DIRECTORY`, `LONGO_SESSION_DIRECTORY` and `LONGO_PRODUCT_STATE_FILE` as needed. Back up private configuration and sessions before moving data, and verify projects, sessions, model configuration and workspace ownership against the copy. See the [Product Host documentation](../reference/PRODUCT_HOST.md) for directory locations and permissions.

## Installation and security

See the [project README](../../README.md) for launch and build instructions. Model credentials are managed by the Host; clients do not own runtime secrets or authority. Secure storage and sandbox capabilities must be verified independently on each operating system. See the [threat model](../reference/THREAT_MODEL.md).

Plan mode can read the project and produce a plan on native Windows. Its command dispatcher rejects execution under every approval policy.

Before recording a new task, the Java Host checks any configured OCI runtime's host filesystem and executable. Coding runs without OCI require the local sandbox launcher under `REQUEST_APPROVAL` or `AUTO_REVIEW`. The local sandbox uses macOS Seatbelt or Linux bubblewrap. Native Windows cannot provide this command boundary. With no configured OCI, `FULL_ACCESS` selects unconfined host execution. The runner validates its execution environment again when opened. Platform qualification also requires the packaged smoke, which checks onboarding, renderer startup and Java process cleanup before attempting task submission. See the [Windows job in Desktop platform evidence](https://github.com/ohyusu/longo/actions/workflows/desktop-platform.yml) for a specific build.

On Ubuntu runners restricting unprivileged user namespaces, the Desktop test loads a temporary AppArmor profile for the exact unpacked Electron executable so Chromium can use its sandbox. The profile is removed when the package command exits. This verifies the unpacked application; launching an installed DEB or AppImage under a distribution’s default policy requires a separate installation test.

Longo Code remains a Developer Preview. Source execution, model effectiveness, signed installers and production deployment qualification are distinct acceptance scopes. The current version does not promise arbitrary remote workspaces, every model/tool combination or automated production delivery. Distribution and platform support depend on actual verification; see the [release criteria](../reference/RELEASE_CRITERIA.md).
