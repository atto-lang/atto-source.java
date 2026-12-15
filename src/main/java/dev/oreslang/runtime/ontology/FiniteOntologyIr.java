package dev.oreslang.runtime.ontology;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Finite positive data-profile validator only; never grants authority. */
public final class FiniteOntologyIr {
  public enum Status { COMPLETE, INVALID, INDETERMINATE }
  private static final String HEADER = "ATTO-ONTOLOGY-FINITE/1";
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,63}");
  private static final Pattern VAR = Pattern.compile("\\?[A-Za-z_][A-Za-z0-9_]{0,62}");
  private FiniteOntologyIr() {}

  private static boolean atom(String[] a, Map<String, String> constants,
      Map<String, String[]> relations, Map<String, String> vars, boolean head, boolean ground) {
    String[] types = relations.get(a[0]);
    if (types == null || types.length != a.length - 1) return false;
    for (int i = 1; i < a.length; i++) {
      String t = a[i], expected = types[i - 1];
      if (!ground && VAR.matcher(t).matches()) {
        String prev = vars.get(t);
        if (prev == null) {
          if (head) return false;
          vars.put(t, expected);
        } else if (!prev.equals(expected)) return false;
      } else if (!expected.equals(constants.get(t))) return false;
    }
    return true;
  }

  /** Caller must bound byte acquisition; errors never expose a partial document. */
  public static Status check(byte[] bytes) {
    if (bytes == null) return Status.INVALID;
    if (bytes.length > 65536) return Status.INDETERMINATE;
    for (byte b : bytes) if (b != 10 && (b < 33 || b > 126)) return Status.INVALID;
    String[] lines = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
    if (lines.length < 2 || !HEADER.equals(lines[0]) || !lines[lines.length - 1].isEmpty()) return Status.INVALID;
    if (lines.length - 2 > 512) return Status.INDETERMINATE;
    Map<String, String> constants = new HashMap<>();
    Map<String, String[]> relations = new HashMap<>();
    Set<String> rules = new HashSet<>();
    int section = -1;
    String prior = "";
    for (int i = 1; i < lines.length - 1; i++) {
      String line = lines[i];
      if (line.length() > 1024) return Status.INDETERMINATE;
      String[] f = line.split("\\|", -1);
      int s = f[0].length() == 1 ? "CRFQ".indexOf(f[0]) : -1;
      if (s < 0 || s < section || (s == section && line.compareTo(prior) <= 0)) return Status.INVALID;
      section = s;
      prior = line;
      for (String field : f) if (field.isEmpty()) return Status.INVALID;
      switch (f[0]) {
        case "C":
          if (f.length != 3 || !ID.matcher(f[1]).matches() || !ID.matcher(f[2]).matches()
              || constants.putIfAbsent(f[1], f[2]) != null) return Status.INVALID;
          break;
        case "R":
          if (f.length > 10) return Status.INDETERMINATE;
          if (f.length < 2 || relations.containsKey(f[1])) return Status.INVALID;
          for (int j = 1; j < f.length; j++) if (!ID.matcher(f[j]).matches()) return Status.INVALID;
          relations.put(f[1], java.util.Arrays.copyOfRange(f, 2, f.length));
          break;
        case "F":
          if (f.length < 2 || !atom(java.util.Arrays.copyOfRange(f, 1, f.length), constants,
              relations, new HashMap<>(), false, true)) return Status.INVALID;
          break;
        case "Q":
          if (f.length > 11) return Status.INDETERMINATE;
          if (f.length < 3 || !ID.matcher(f[1]).matches() || !rules.add(f[1])) return Status.INVALID;
          Map<String, String> vars = new HashMap<>();
          for (int j = 3; j < f.length; j++) if (!atom(f[j].split(",", -1), constants,
              relations, vars, false, false)) return Status.INVALID;
          if (!atom(f[2].split(",", -1), constants, relations, vars, true, false)) return Status.INVALID;
          break;
        default: return Status.INVALID;
      }
    }
    return Status.COMPLETE;
  }
}
