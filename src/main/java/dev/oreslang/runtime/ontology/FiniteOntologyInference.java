package dev.oreslang.runtime.ontology;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;

/** Host-only finite positive closure. No authority or trusted fact publication. */
public final class FiniteOntologyInference {
  private FiniteOntologyInference() {}
  public record Result(Status status, List<List<String>> facts, long work) {}
  private record Rule(List<String> head, List<List<String>> body) {}
  private static final class Exhausted extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
  private static final class Run {
    final int maxFacts;
    final long maxWork;
    long work;
    int count;
    final Map<String, Set<List<String>>> db = new TreeMap<>();
    Run(int maxFacts, long maxWork) { this.maxFacts = maxFacts; this.maxWork = maxWork; }
    void charge() { if (work >= maxWork) throw new Exhausted(); work++; }
    boolean insert(List<String> tuple) {
      charge();
      Set<List<String>> rows = db.get(tuple.get(0));
      if (rows.contains(tuple)) return false;
      if (count >= maxFacts) throw new Exhausted();
      rows.add(tuple); count++; return true;
    }
    boolean join(Rule rule, int depth, Map<String,String> env,
        Map<String,List<List<String>>> snapshot) {
      charge();
      if (depth == rule.body().size()) {
        var head = new ArrayList<String>();
        for (String t : rule.head()) head.add(t.startsWith("?") ? env.get(t) : t);
        return insert(List.copyOf(head));
      }
      boolean changed = false;
      List<String> atom = rule.body().get(depth);
      for (List<String> row : snapshot.get(atom.get(0))) {
        charge();
        Map<String,String> next = new HashMap<>(env);
        boolean match = true;
        for (int i = 1; i < atom.size(); i++) {
          String term = atom.get(i), value = row.get(i);
          if (term.startsWith("?")) {
            String old = next.putIfAbsent(term, value);
            if (old != null && !old.equals(value)) { match = false; break; }
          } else if (!term.equals(value)) { match = false; break; }
        }
        if (match) changed |= join(rule, depth + 1, next, snapshot);
      }
      return changed;
    }
  }
  private static Result failure(Status status) { return new Result(status, List.of(), 0); }
  /** Input acquisition and exclusive ownership are caller obligations. Work units
   * are logical, implementation-local and not a physical CPU or heap guarantee.
   * The same private snapshot is checked and interpreted; no partial facts escape. */
  public static Result evaluate(byte[] input, int maxFacts, long maxWork) {
    if (maxFacts < 0 || maxFacts > 4096 || maxWork < 0 || maxWork > 1000000 || input == null)
      return failure(Status.INVALID);
    if (input.length > 65536) return failure(Status.INDETERMINATE);
    byte[] bytes = input.clone();
    Status status = FiniteOntologyIr.check(bytes);
    if (status != Status.COMPLETE) return failure(status);
    Run run = new Run(maxFacts, maxWork);
    List<Rule> rules = new ArrayList<>();
    try {
      String[] lines = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
      for (int i = 1; i < lines.length - 1; i++) {
        String[] f = lines[i].split("\\|", -1);
        switch (f[0]) {
          case "R" -> run.db.put(f[1], new LinkedHashSet<>());
          case "F" -> run.insert(List.of(Arrays.copyOfRange(f, 1, f.length)));
          case "Q" -> {
            List<List<String>> body = new ArrayList<>();
            for (int j = 3; j < f.length; j++) body.add(List.of(f[j].split(",", -1)));
            rules.add(new Rule(List.of(f[2].split(",", -1)), List.copyOf(body)));
          }
          default -> { /* validated constant declarations */ }
        }
      }
      boolean changed;
      do {
        run.charge(); changed = false;
        Map<String,List<List<String>>> snapshot = new TreeMap<>();
        for (var entry : run.db.entrySet()) {
          run.charge();
          var rows = new ArrayList<List<String>>();
          for (var row : entry.getValue()) { run.charge(); rows.add(row); }
          snapshot.put(entry.getKey(), rows);
        }
        for (Rule rule : rules) {
          run.charge();
          // Recursion depth <= eight body atoms, already checked by decoder.
          changed |= run.join(rule, 0, Map.of(), snapshot);
        }
      } while (changed);
      var result = new ArrayList<List<String>>();
      for (var rows : run.db.values()) for (var row : rows) { run.charge(); result.add(row); }
      // ASCII identifiers contain no comma. Tuple comparison must nevertheless
      // distinguish prefix terms: compare each string and then the tuple length.
      result.sort((a,b) -> {
        for (int i=0; i<Math.min(a.size(), b.size()); i++) {
          int c=a.get(i).compareTo(b.get(i)); if (c!=0) return c;
        }
        return Integer.compare(a.size(), b.size());
      });
      return new Result(Status.COMPLETE, List.copyOf(result), run.work);
    } catch (Exhausted e) { return failure(Status.INDETERMINATE); }
  }
}
