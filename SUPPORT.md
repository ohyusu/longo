# Support

English | [简体中文](SUPPORT.zh.md)

Longo is a Developer Preview. Community support is best effort; the
project does not currently publish a support SLA or a production-readiness
commitment.

## Where to ask

- **Reproducible bugs:** open a
  [GitHub issue](https://github.com/ohyusu/longo/issues) with the
  information below.
- **Feature or design proposals:** search existing issues first, then open an
  issue describing the use case and the correctness boundary involved. Discuss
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
- whether a Provider, database, container runtime or optional Maven profile was
  involved;
- whether an external Tool may have been dispatched before the failure.

Remove credentials, prompts, model transcripts, Tool arguments, session data
and other sensitive material before posting. For timeout or cancellation after
dispatch, do not retry a WRITE solely because the client observed a failure;
the outcome may be `UNKNOWN`.

## Self-service references

- [Quickstart and module overview](README.md)
- [Documentation navigation](docs/README.md)
- [Operations runbook](docs/reference/OPERATIONS_RUNBOOK.zh.md)
- [Capabilities and limitations](docs/reference/CAPABILITY_COMPOSITION.md)
- [Compatibility policy](docs/COMPATIBILITY_POLICY.md)
