let modulePromise: Promise<typeof import("./model-profile-menu")> | undefined;

/** One shared chunk load; a rejected attempt must not become a permanent menu owner. */
export function loadModelProfileMenu(): Promise<typeof import("./model-profile-menu")> {
  modulePromise ??= import("./model-profile-menu").catch((cause: unknown) => {
    modulePromise = undefined;
    throw cause;
  });
  return modulePromise;
}
