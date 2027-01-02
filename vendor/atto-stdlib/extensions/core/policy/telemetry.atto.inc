
  // Java only: spans that record nothing until a provider is installed, finished
  // spans, their batch and its OTLP JSON. Nothing here reads a clock or the network.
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

  // OTLP JSON fixed64 Unix timestamps must be quoted decimal strings.
  // Negative accumulation also supports the signed int64 minimum safely.
  pub fnc int_text(int value): String {
    val digits = arr["0", "1", "2", "3", "4", "5", "6", "7", "8", "9"];
    if value == 0; do return "0"; fi
    val powers = arr[
      -1000000000000000000, -100000000000000000,
      -10000000000000000, -1000000000000000,
      -100000000000000, -10000000000000, -1000000000000,
      -100000000000, -10000000000, -1000000000,
      -100000000, -10000000, -1000000, -100000,
      -10000, -1000, -100, -10, -1
    ];
    let int remaining = value > 0 ? -value : value;
    let String result = "";
    for (const power of powers) {
      let int digit = 0;
      if remaining <= power; do
        if remaining <= power * 8; do
          set remaining <- remaining - power * 8;
          set digit <- digit + 8;
        fi
        if remaining <= power * 4; do
          set remaining <- remaining - power * 4;
          set digit <- digit + 4;
        fi
        if remaining <= power * 2; do
          set remaining <- remaining - power * 2;
          set digit <- digit + 2;
        fi
        if remaining <= power; do
          set remaining <- remaining - power;
          set digit <- digit + 1;
        fi
      fi
      if digit > 0 || result != ""; do
        set result <- result + digits.get(digit);
      fi
    }
    return value < 0 ? "-" + result : result;
  }

  // Reject any JSON metacharacters or non-hex ID characters without
  // arbitrary string escaping. The internal bridge separately enforces
  // exact W3C 32/16 hex character lengths and nonzero IDs.
  pub fnc is_lower_hex(String input): bool {
    if input == ""; do return false; fi
    let String rest = input;
    for (const digit of arr[
        "0", "1", "2", "3", "4", "5", "6", "7",
        "8", "9", "a", "b", "c", "d", "e", "f"]) {
      set rest <- rest.replace_literal(digit, "");
    }
    return rest == "";
  }

  // Source-level W3C ID guard: count each hex digit by literal splits.
  // This runs only at explicit recording-object construction, not on the
  // tracing-disabled automatic probe path. Split-based counting is chosen
  // because a string length intrinsic is not yet exposed in core Atto.
  // The trusted runtime bridge independently validates IDs without splits.
  pub fnc is_exact_lower_hex(String input, int expected_length): bool {
    if !is_lower_hex(input) || expected_length < 1; do return false; fi
    let int count = 0;
    for (const digit of arr[
        "0", "1", "2", "3", "4", "5", "6", "7",
        "8", "9", "a", "b", "c", "d", "e", "f"]) {
      val pieces = input.split_literal(digit);
      set count <- count + pieces.size - 1;
    }
    return count == expected_length && input.replace_literal("0", "") != "";
  }

  pub fnc operation_name(int operation_id): String {
    if operation_id == 100; do return "atto.function"; fi
    if operation_id == 200; do return "HTTP CLIENT"; fi
    if operation_id == 201; do return "HTTP SERVER"; fi
    if operation_id == 501; do return "Actor.receive"; fi
    return "atto.operation";
  }

  // Immutable, low-cardinality observation record for the future native
  // collector actor. This is NOT a live mutable Span, runtime capability,
  // JSON string or OTLP ExportTraceServiceRequest.
  pub define class CompletedSpan as
    pub val String trace_id;
    pub val String span_id;
    pub val String parent_span_id;
    pub val int operation_id;
    pub val int kind;
    pub val int start_unix_ns;
    pub val int end_unix_ns;
    pub val int http_status;
    pub val bool failed;

    // Module-private: completed_span() validates the W3C hex IDs first.
    constructor(
        String trace_id, String span_id, String parent_span_id,
        int operation_id, int kind, int start_unix_ns, int end_unix_ns,
        int http_status, bool failed) {
      if operation_id < 1 || kind < 1 || kind > 5 ||
          start_unix_ns < 1 || end_unix_ns < start_unix_ns ||
          http_status < 0 || http_status > 599; do
        throw! new Error("telemetry: invalid completed span metadata");
      fi
      // Trusted internal bridge must validate W3C hex ID dimensions before
      // a value enters this actor-owned class. No bearer authorization comes
      // from these strings. No arbitrary user labels or body are stored.
      self.trace_id = trace_id;
      self.span_id = span_id;
      self.parent_span_id = parent_span_id;
      self.operation_id = operation_id;
      self.kind = kind;
      self.start_unix_ns = start_unix_ns;
      self.end_unix_ns = end_unix_ns;
      self.http_status = http_status;
      self.failed = failed;
    }

    // A protobuf-JSON Span record with fixed low-cardinality names.
    // The IDs were checked as lowercase hex at construction; no source
    // labels, credentials or arbitrary metadata enter the JSON body.
    pub fnc to_otlp_span_json(): String {
      val String parent = self.parent_span_id == "" ? "" :
        ",\"parentSpanId\":\"" + self.parent_span_id + "\"";
      val String status = self.failed ? ",\"status\":{\"code\":2}" : "";
      return "{\"traceId\":\"" + self.trace_id
        + "\",\"spanId\":\"" + self.span_id + "\""
        + parent
        + ",\"name\":\"" + operation_name(self.operation_id) + "\""
        + ",\"kind\":" + int_text(self.kind)
        + ",\"startTimeUnixNano\":\"" + int_text(self.start_unix_ns) + "\""
        + ",\"endTimeUnixNano\":\"" + int_text(self.end_unix_ns) + "\""
        + status + "}";
    }
  end

  // Strictly actor-owned batch backing. A collector actor must own this
  // object and serialize access through its mailbox; callers may transport
  // immutable CompletedSpan values but NEVER share a mutable SpanBatch.
  // A full batch drops observations without blocking the actor or expanding.
  // This does not export, format JSON, allocate sockets or flush on shutdown.
  pub define class SpanBatch as
    let int capacity;
    let mut Array<CompletedSpan> entries = new Array<CompletedSpan>();
    let mut int dropped = 0;

    pub constructor(int capacity) {
      if capacity < 1 || capacity > 65536; do
        throw! new Error("telemetry: batch capacity must be 1..65536");
      fi
      self.capacity = capacity;
    }

    pub offer(mut self)(CompletedSpan item): bool {
      if self.entries.size >= self.capacity; do
        if self.dropped < 2147483647; do
          self.dropped = self.dropped + 1;
        fi
        return false;
      fi
      self.entries.add(item);
      return true;
    }

    pub count(): int {
      return self.entries.size;
    }

    pub dropped_count(): int {
      return self.dropped;
    }

    pub at(int index): CompletedSpan {
      return self.entries.get(index);
    }

    // Pure bounded proto3 JSON ExportTraceServiceRequest encoder.
    // Large actor queues must split batches into <=64 spans; this avoids
    // unbounded string construction before the POST byte budget admission.
    // Keep records until *validated* OTLP acceptance, not merely HTTP 200.
    pub fnc to_otlp_json(): String {
      if self.entries.size < 1 || self.entries.size > 64; do
        throw! new Error("telemetry: OTLP batch must contain 1..64 spans");
      fi
      let String encoded = "";
      for (const item of self.entries) {
        if encoded != ""; do set encoded <- encoded + ","; fi
        set encoded <- encoded + item.to_otlp_span_json();
      }
      return "{\"resourceSpans\":[{\"resource\":{\"attributes\":["
          + "{\"key\":\"service.name\",\"value\":{\"stringValue\":\"atto\"}}"
          + "]},\"scopeSpans\":[{\"scope\":{\"name\":\"ores.std/telemetry\"},"
          + "\"spans\":[" + encoded + "]}]}]}";
    }

    // Collector-owned acknowledgement. Only invoke after a verified reply
    // with no rejected spans/partialSuccess. Counter remains cumulative.
    pub fnc clear_acked(mut self)(): void {
      self.entries = new Array<CompletedSpan>();
      return;
    }
  end

  pub fnc completed_span(
      String trace_id, String span_id, String parent_span_id,
      int operation_id, int kind, int start_unix_ns, int end_unix_ns,
      int http_status, bool failed): CompletedSpan {
    if !is_exact_lower_hex(trace_id, 32) || !is_exact_lower_hex(span_id, 16) ||
        (parent_span_id != "" && !is_exact_lower_hex(parent_span_id, 16)); do
      throw! new Error("telemetry: invalid completed span metadata");
    fi
    return new CompletedSpan(trace_id, span_id, parent_span_id,
        operation_id, kind, start_unix_ns, end_unix_ns, http_status, failed);
  }

  pub fnc span_batch(int capacity): SpanBatch {
    return new SpanBatch(capacity);
  }

  // The OTLP network exporter lives in std/telemetry_otlp, so importing
  // span and sampling policy never requires the NETWORK capability.

  pub fnc export_queue_admissible(int queued, int capacity, int new_bytes, int bytes_remaining): bool {
    if queued < 0 || capacity < 1 || queued >= capacity then return false; fi
    if new_bytes < 0 || bytes_remaining < 0 then return false; fi
    return new_bytes <= bytes_remaining;
  }

  fnc lower_hex(int scalar): bool {
    return (scalar >= 48 && scalar <= 57) ||
           (scalar >= 97 && scalar <= 102);
  }

  pub fnc traceparent_v00_header_valid(String header): bool {
    let points = header.codepoints();
    if points.size != 55 then return false; fi
    if points.get(0) != 48 || points.get(1) != 48 then return false; fi
    if points.get(2) != 45 || points.get(35) != 45 ||
       points.get(52) != 45 then return false; fi
    let mut bool trace_nonzero = false;
    let mut bool parent_nonzero = false;
    for (let int i = 3; i <= 54; set i <- i + 1) {
      if i != 35 && i != 52; do
        let int scalar = points.get(i);
        if !lower_hex(scalar) then return false; fi
        if scalar != 48; do
          if i >= 3 && i <= 34 then set trace_nonzero <- true; fi
          if i >= 36 && i <= 51 then set parent_nonzero <- true; fi
        fi
      fi
    }
    return trace_nonzero && parent_nonzero;
  }
