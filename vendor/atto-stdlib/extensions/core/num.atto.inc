  // The shared unit calls this checked_div_trunc. Kept here because programs for
  // this backend may use the older name (atto-source.java#1769).
  pub fnc checked_div(int left, int right): Option<int> {
    return checked_div_trunc(left, right);
  }
