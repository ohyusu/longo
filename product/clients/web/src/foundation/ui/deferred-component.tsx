import { useEffect, useState, type ComponentType, type ReactNode } from "react";

type DeferredState<Props extends object> =
  | { readonly status: "pending" }
  | { readonly status: "failed" }
  | { readonly status: "ready"; readonly component: ComponentType<Props> };

/**
 * Shares only module loading. The mounted view owns pending/failure state;
 * loaded business components retain their own state and receive current props.
 */
export function createDeferredComponent<Props extends object>(
  load: () => Promise<ComponentType<Props>>,
  fallback: {
    readonly pending: (props: Props) => ReactNode;
    readonly failed: (props: Props, retry: () => void) => ReactNode;
  },
): ComponentType<Props> {
  let loaded: ComponentType<Props> | undefined;
  let inFlight: Promise<ComponentType<Props>> | undefined;
  const loadShared = () => {
    if (loaded !== undefined) return Promise.resolve(loaded);
    inFlight ??= Promise.resolve().then(load).then((component) => {
      loaded = component;
      return component;
    }).catch((cause: unknown) => {
      inFlight = undefined;
      throw cause;
    });
    return inFlight;
  };

  return function DeferredComponent(props: Props) {
    const [state, setState] = useState<DeferredState<Props>>(() => loaded === undefined
      ? { status: "pending" }
      : { status: "ready", component: loaded });
    useEffect(() => {
      if (state.status !== "pending") return;
      let current = true;
      void loadShared().then((component) => {
        if (current) setState({ status: "ready", component });
      }, () => {
        if (current) setState({ status: "failed" });
      });
      return () => { current = false; };
    }, [state.status]);

    if (state.status === "ready") {
      const Component = state.component;
      return <Component {...props} />;
    }
    return state.status === "failed"
      ? fallback.failed(props, () => setState({ status: "pending" }))
      : fallback.pending(props);
  };
}
