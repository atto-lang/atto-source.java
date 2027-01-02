
  // Compatibility export for the original Java stdlib selector.
  pub fnc window(int generation, int capacity_bytes): ReplayWindow {
    return new_window(generation, capacity_bytes);
  }
