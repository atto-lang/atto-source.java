  // Checked families that only this backend has so far (from
  // atto-source.java#1769; checked_* return Option like checked_add).
  pub fnc can_div(int left, int right): bool {
    if right == 0 then return false; fi
    return !(left == -9223372036854775808 && right == -1);
  }

  pub fnc checked_mul(int left, int right): Option<int> {
    if !can_mul(left, right) then return None; fi
    return Some(left * right);
  }

  pub fnc checked_div(int left, int right): Option<int> {
    if !can_div(left, right) then return None; fi
    return Some(Integer.div_trunc(left, right));
  }

  pub fnc checked_rem(int left, int right): Option<int> {
    if !can_div(left, right) then return None; fi
    return Some(Integer.rem(left, right));
  }

  pub fnc checked_neg(int value): Option<int> {
    if value == -9223372036854775808 then return None; fi
    return Some(0 - value);
  }

  pub fnc checked_abs(int value): Option<int> {
    if value == -9223372036854775808 then return None; fi
    if value < 0 then return Some(0 - value); fi
    return Some(value);
  }
