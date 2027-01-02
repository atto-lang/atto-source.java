
  // Java keeps these functions of its own: signed indexes, endpoints, strides and
  // windows read with get_copy.
  pub fnc normalize_index(int index, int length): int {
    if length <= 0; do return -1; fi
    if index >= 0; do
      if index < length; do return index; fi
      return -1;
    fi
    if index < -length; do return -1; fi
    return length + index;
  }

  // Candidate collection indexing accepts -len <= index < len.
  // Distinct from valid_index to avoid overloading the meaning of "valid".
  pub fnc valid_signed_index(int index, int length): bool {
    return normalize_index(index, length) >= 0;
  }

  // Explicit half-open endpoints permit [0,length], including an empty
  // container. Omitted negative-stride end (-1 sentinel) is NOT represented.
  pub fnc normalize_bound(int bound, int length): int {
    if length < 0; do return -1; fi
    if bound >= 0; do
      if bound <= length; do return bound; fi
      return -1;
    fi
    if bound < -length; do return -1; fi
    return length + bound;
  }

  pub fnc valid_endpoints(int start, int end_bound, int length): bool {
    return normalize_bound(start, length) >= 0 &&
           normalize_bound(end_bound, length) >= 0;
  }

  // Positive-step range element count, 0 for a valid empty/reversed interval,
  // and -1 for an invalid explicit bound. No unchecked addition/multiplication.
  pub fnc range_len(int start, int end_bound, int length): int {
    val int first = normalize_bound(start, length);
    val int last = normalize_bound(end_bound, length);
    if first < 0 || last < 0; do return -1; fi
    if first >= last; do return 0; fi
    return last - first;
  }

  // Java's older name for valid_range.
  pub fnc valid_window(int offset, int count, int length): bool {
    return valid_range(offset, count, length);
  }

  // This scalar helper supports only positive stride. Reverse/strided view
  // constructors must remain compiler-gated until their representation ships.
  pub fnc valid_strided_window(int offset, int stride, int count, int length): bool {
    if stride <= 0 || count < 0; do return false; fi
    if !valid_window(offset, 0, length); do return false; fi
    if count == 0; do return true; fi
    if offset >= length; do return false; fi
    return count - 1 <= Integer.div_trunc(length - 1 - offset, stride);
  }

  // Local-only helpers for copyable integer elements. Array<int>.get_copy()
  // is checked by the language's named-owner and Copy<int> rules.
  // The caller passes rt borrow array; the helper never consumes the Array owner.
  // No borrowed element or pointer is returned, even when index is invalid.
  pub fnc get_copy_int(borrow Array<int> values, int offset,
                       int count, int index): Option<int> {
    if !valid_window(offset, count, values.size); do
      return None;
    fi
    val int relative = normalize_index(index, count);
    if relative < 0; do return None; fi
    return values.get_copy(offset + relative);
  }

  pub fnc first_copy_int(borrow Array<int> values, int offset,
                         int count): Option<int> {
    if !valid_window(offset, count, values.size); do return None; fi
    if count == 0; do return None; fi
    return values.get_copy(offset);
  }

  pub fnc last_copy_int(borrow Array<int> values, int offset,
                        int count): Option<int> {
    if !valid_window(offset, count, values.size); do return None; fi
    if count == 0; do return None; fi
    // Validation establishes offset + count - 1 < values.size without overflow.
    return values.get_copy(offset + count - 1);
  }

  // Negative-stride arithmetic preflight. MIN_INT is treated specially so
  // negating the signed stride never overflows. A zero-count window is legal
  // only when its offset is in [0,length]; this helper is not a view ctor.
  pub fnc valid_reverse_window(int offset, int stride,
                               int count, int length): bool {
    if stride >= 0 || count < 0; do return false; fi
    if !valid_window(offset, 0, length); do return false; fi
    if count == 0; do return true; fi
    if offset >= length; do return false; fi
    if stride == -9223372036854775808; do
      return count == 1;
    fi
    return count - 1 <= Integer.div_trunc(offset, 0 - stride);
  }

