export function createCredentialMutationQueue(): <Result>(
  mutation: () => Promise<Result>,
) => Promise<Result> {
  let tail: Promise<void> = Promise.resolve();
  return <Result>(mutation: () => Promise<Result>): Promise<Result> => {
    const result = tail.then(mutation, mutation);
    tail = result.then(() => undefined, () => undefined);
    return result;
  };
}

/**
 * Publish the credential before configuration, whose current fact is owned by
 * Java. A failed configuration acknowledgement does not authorize rollback.
 */
export async function publishCredentialAndConfiguration<Result>({
  replacement,
  write,
  commit,
}: {
  readonly replacement?: string;
  readonly write: (credential: string) => Promise<void>;
  readonly commit: () => Promise<Result>;
}): Promise<Result> {
  if (replacement !== undefined) await write(replacement);
  return commit();
}
