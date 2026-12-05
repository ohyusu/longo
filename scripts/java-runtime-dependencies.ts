/** A flat JVM classpath must not silently merge independently resolved SDK versions. */
export function assertSingleJavaDependencyVersion(
  components: readonly { group?: unknown; name?: unknown; version?: unknown }[],
): void {
  const versions = new Map<string, Set<string>>();
  for (const component of components) {
    if (typeof component.group !== "string" || component.group.trim().length === 0
      || typeof component.name !== "string" || component.name.trim().length === 0
      || typeof component.version !== "string" || component.version.trim().length === 0) {
      throw new Error("Java runtime dependency is missing its Maven group, name or version");
    }
    const coordinate = `${component.group}:${component.name}`;
    const observed = versions.get(coordinate) ?? new Set<string>();
    observed.add(component.version);
    versions.set(coordinate, observed);
  }
  const conflicts = [...versions]
    .filter(([, observed]) => observed.size > 1)
    .map(([coordinate, observed]) => `${coordinate} [${[...observed].sort().join(", ")}]`)
    .sort();
  if (conflicts.length > 0) {
    throw new Error(`Conflicting Java runtime dependencies cannot share one classpath:\n${conflicts.join("\n")}`);
  }
}
