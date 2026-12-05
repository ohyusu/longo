export type SmokeReleaseGate = "initial-response" | "candidate-response";

const RELEASE_MARKERS: Readonly<Record<SmokeReleaseGate, string>> = Object.freeze({
  // Establish the first governed tool boundary before the workflow submits
  // steering. Otherwise the model stream is still in-flight and a legitimate
  // safe-boundary control can cancel the fixture response before its approval
  // is observable.
  "initial-response": "[desktop-smoke] daily-task-sent\n",
  "candidate-response": "[desktop-smoke] daily-steering-consumed\n",
});

export function newlyObservedReleaseGates(
  outputTail: string,
  observed: ReadonlySet<SmokeReleaseGate>,
): readonly SmokeReleaseGate[] {
  return (Object.entries(RELEASE_MARKERS) as readonly [SmokeReleaseGate, string][])
    .filter(([gate, marker]) => !observed.has(gate) && outputTail.includes(marker))
    .map(([gate]) => gate);
}
