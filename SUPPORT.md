# Support

English | [简体中文](SUPPORT.zh.md)

Longo is a developer preview. Support is provided through GitHub on a best-effort basis, without a service-level agreement or production-readiness guarantee.

## Where to ask

- **Reproducible bugs:** open a
  [GitHub issue](https://github.com/ohyusu/longo/issues) with the
  information below.
- **Feature or design proposals:** search existing issues first, then open an
  issue describing what you want to accomplish and the behavior you need. Discuss
  substantial public API or architecture work before implementation.
- **Security vulnerabilities:** do not use a public issue. Follow
  [SECURITY.md](SECURITY.md) and use GitHub private vulnerability reporting when
  available.

The repository does not currently designate a separate real-time support or
chat channel. Important decisions should remain in searchable repository
issues or pull requests.

## Information to include

A useful report contains:

- the commit or version;
- JDK version, operating system and architecture;
- the exact command or minimal reproducer;
- expected and actual behavior;
- the smallest relevant log, exception or event sequence;
- whether a provider, database, container runtime or optional Maven profile was involved; for Longo Code startup failures, include the selected approval policy and command launcher, without credentials;
- whether an external Tool may have been dispatched before the failure.

Remove credentials, prompts, model transcripts, Tool arguments, session data
and other sensitive material before posting. For timeout or cancellation after
dispatch, do not retry a WRITE solely because the client observed a failure;
the outcome may be `UNKNOWN`.

## Documentation

- [Quickstart and module overview](README.md)
- [Documentation navigation](docs/README.md)
- [Operations runbook](docs/reference/OPERATIONS_RUNBOOK.md)
- [Capabilities and limitations](docs/reference/CAPABILITY_COMPOSITION.md)
- [Compatibility policy](docs/COMPATIBILITY_POLICY.md)
