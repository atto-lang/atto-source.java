
  // Java only: a span that records nothing until a provider is installed. The compiler
  // knows it, for `using telemetry.span(...)`. Finished spans, their batch and the trace
  // header are in alloc/spans, and the OTLP JSON is in std/otlp.
  pub define class Span as
    pub val String name;
    let mut bool ended = false;

    pub constructor(String name) {
      self.name = name;
    }

    // The default provider is non-recording: it does not construct events or
    // sample the monotonic clock and has no cross-actor state.
    pub fnc is_recording(): bool {
      return false;
    }

    pub fnc is_ended(): bool {
      return self.ended;
    }

    pub fnc finish(mut self)(): void {
      if self.ended; do
        return;
      fi
      self.ended = true;
      return;
    }
  end

  // This is an explicit manual span, not an automatic compiler probe. A
  // tracing-disabled application calling this method still pays for a Span
  // value; compiler-inserted probes MUST bypass guest APIs when disabled.
  pub fnc span(String name): Span {
    return new Span(name);
  }

  pub fnc span(): Span {
    return new Span("span");
  }
