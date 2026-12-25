package dev.oreslang.runtime.ontology;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;

/** Independent host trace verifier. No capability or provenance assertion. */
public final class FiniteOntologyCertificate {
  private FiniteOntologyCertificate() {}
  private static final String HEADER = "ATTO-ONTOLOGY-TRACE/1";
  public record Result(Status status, List<List<String>> facts, long work) {}
  private record Rule(List<String> head, List<List<String>> body, SortedMap<String,String> types) {}
  private static final class Limit extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
  private static final class Budget {
    final long max; long used;
    Budget(long max) { this.max = max; }
    void charge() { if (used >= max) throw new Limit(); used++; }
  }
  private static Result failure(Status status) { return new Result(status, List.of(), 0); }
  private static List<String> ground(List<String> atom, Map<String,String> env) {
    var row = new ArrayList<String>(atom.size());
    for (String t : atom) row.add(t.startsWith("?") ? env.get(t) : t);
    return List.copyOf(row);
  }
  private static boolean enabled(Rule rule, Map<String,String> env, Set<List<String>> known) {
    for (var atom : rule.body()) if (!known.contains(ground(atom,env))) return false;
    return true;
  }
  private static boolean saturated(Rule rule, List<String> vars, int depth, Map<String,String> env,
      Map<String,List<String>> domains, Set<List<String>> known, Budget b) {
    b.charge();
    if (depth == vars.size()) return !enabled(rule,env,known) || known.contains(ground(rule.head(),env));
    String v = vars.get(depth);
    for (String c : domains.getOrDefault(rule.types().get(v), List.of())) {
      env.put(v,c);
      if (!saturated(rule,vars,depth+1,env,domains,known,b)) return false;
    }
    env.remove(v);
    return true;
  }
  /** Caller bounds acquisition and owns both byte arrays exclusively during copying.
   * COMPLETE proves the least positive closure relative to these snapshots only.
   * Work counts the candidate portable verifier units for valid complete traces;
   * physical allocation failures must deny admission. */
  public static Result verify(byte[] input, byte[] trace, int maxFacts, long maxWork) {
    if (input == null || trace == null || maxFacts < 0 || maxFacts > 4096 || maxWork < 0 || maxWork > 1000000)
      return failure(Status.INVALID);
    if (input.length > 65536 || trace.length > 262144) return failure(Status.INDETERMINATE);
    byte[] program = input.clone(), proof = trace.clone();
    Status status = FiniteOntologyIr.check(program);
    if (status != Status.COMPLETE) return failure(status);
    for (byte c : proof) if (c != 10 && (c < 33 || c > 126)) return failure(Status.INVALID);
    String[] steps = new String(proof, StandardCharsets.US_ASCII).split("\n", -1);
    if (steps.length < 2 || !HEADER.equals(steps[0]) || !steps[steps.length-1].isEmpty()) return failure(Status.INVALID);
    if (steps.length-2 > 4096) return failure(Status.INDETERMINATE);
    Budget b = new Budget(maxWork);
    Map<String,String> constants = new TreeMap<>();
    Map<String,List<String>> domains = new TreeMap<>(), relations = new TreeMap<>();
    Map<String,Rule> rules = new TreeMap<>();
    Set<List<String>> known = new HashSet<>();
    try {
      String[] lines = new String(program, StandardCharsets.US_ASCII).split("\n", -1);
      for (int i=1; i<lines.length-1; i++) {
        String[] f = lines[i].split("\\|", -1);
        switch (f[0]) {
          case "C" -> { b.charge(); constants.put(f[1],f[2]); domains.computeIfAbsent(f[2],k->new ArrayList<>()).add(f[1]); }
          case "R" -> relations.put(f[1],List.of(Arrays.copyOfRange(f,2,f.length)));
          case "F" -> { b.charge(); if (known.size() >= maxFacts) throw new Limit(); known.add(List.of(Arrays.copyOfRange(f,1,f.length))); }
          case "Q" -> {
            b.charge();
            var body = new ArrayList<List<String>>();
            var types = new TreeMap<String,String>();
            for (int j=3; j<f.length; j++) {
              var atom = List.of(f[j].split(",",-1)); body.add(atom);
              var signature = relations.get(atom.get(0));
              for (int k=1; k<atom.size(); k++) if (atom.get(k).startsWith("?")) types.put(atom.get(k),signature.get(k-1));
            }
            rules.put(f[1],new Rule(List.of(f[2].split(",",-1)),List.copyOf(body),types));
          }
          default -> throw new AssertionError("validated record");
        }
      }
      for (int i=1; i<steps.length-1; i++) {
        b.charge();
        if (steps[i].length()>4226) return failure(Status.INVALID);
        String[] f=steps[i].split("\\|",-1);
        if (f.length<2 || !f[0].equals("P")) return failure(Status.INVALID);
        Rule rule=rules.get(f[1]);
        if (rule==null || f.length!=rule.types().size()+2) return failure(Status.INVALID);
        Map<String,String> env=new HashMap<>(); int k=2;
        for (var v:rule.types().entrySet()) {
          b.charge(); String value=f[k++];
          if (!v.getValue().equals(constants.get(value))) return failure(Status.INVALID);
          env.put(v.getKey(),value);
        }
        if (!enabled(rule,env,known)) return failure(Status.INVALID);
        var fact=ground(rule.head(),env);
        if (known.contains(fact)) return failure(Status.INVALID);
        if (known.size()>=maxFacts) throw new Limit();
        known.add(fact);
      }
      for (Rule rule:rules.values()) {
        b.charge();
        if (!saturated(rule,List.copyOf(rule.types().keySet()),0,new HashMap<>(),domains,known,b)) return failure(Status.INVALID);
      }
      var result=new ArrayList<List<String>>();
      for (var row:known) { b.charge(); result.add(row); }
      result.sort((a,c)->{
        for(int i=0;i<Math.min(a.size(),c.size());i++) { int d=a.get(i).compareTo(c.get(i)); if(d!=0)return d; }
        return Integer.compare(a.size(),c.size());
      });
      return new Result(Status.COMPLETE,List.copyOf(result),b.used);
    } catch (Limit exhausted) { return failure(Status.INDETERMINATE); }
  }
}
