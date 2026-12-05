/**
 * Serializes one optimistic-revision stream in invocation order.
 *
 * Product State writes originate from both debounced typing and explicit task
 * boundaries. A rejected write must not poison later writes, so the private
 * tail always settles while each caller still receives its own result.
 */
export function createProductStateWriteQueue<Input, Output>(
  persist: (input: Input) => Promise<Output>,
): (input: Input) => Promise<Output> {
  let tail: Promise<void> = Promise.resolve();
  return (input) => {
    const write = tail.then(() => persist(input));
    tail = write.then(() => undefined, () => undefined);
    return write;
  };
}
