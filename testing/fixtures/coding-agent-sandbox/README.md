# Coding Agent Sandbox

This small standalone Maven project is copied to an operating-system temporary
directory before Longo Code product tests. Tests must operate on the copy,
never on the Longo source repository.

The intentionally incomplete `Calculator.divide` behavior gives coding-agent
tests a safe, deterministic change to make.
