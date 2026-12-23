/**
 * Keeps a snapshot from undoing what a stream has said since it was taken: while one is on its way, stream events wait,
 * and are applied after it. Only the latest snapshot requested counts, and only what arrived since it was requested.
 */
export function snapshotGate() {
  let waiting: (() => void)[] | null = null;
  let latest = 0;
  return {
    /** A stream event. */
    event(apply: () => void): void {
      if (waiting) waiting.push(apply);
      else apply();
    },
    async snapshot<T>(load: () => Promise<T>, apply: (snapshot: T) => void): Promise<void> {
      const mine = ++latest;
      // What an earlier request held back happened before this one: its snapshot contains it.
      waiting = [];
      try {
        const snapshot = await load();
        if (mine === latest) apply(snapshot);
      } finally {
        if (mine === latest) {
          const held = waiting ?? [];
          waiting = null;
          held.forEach((event) => event());
        }
      }
    },
  };
}
