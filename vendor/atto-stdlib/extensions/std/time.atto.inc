  // Existing native Atto process intrinsic. Domain 1 is process-local only.
  pub fnc monotonic_now(): Instant {
    let int ticks = process.monotonic_ns();
    if ticks < 0; do throw! new Error("time.monotonic_now: invalid clock"); fi
    return new Instant(1, ticks);
  }
