// Run: node ci/formal/named-range-residual-reference.mjs
// Finite abstract reference, not proof of compiler integration or native execution.
function checkNamedRanges() {
  // Reference only: no compiler or runtime dependency.
  const low = -4n, high = 3n;
  const values = Array.from({length: 8}, (_, i) => BigInt(i - 4));
  const templates = [];
  for (const a of values) {
    for (const op of ["exact", "below", "above", "atmost", "atleast"]) templates.push([op, a]);
    for (const b of values) templates.push(["between", a, b]);
  }
  function span([op, a, b], lo = low, hi = high) {
    switch (op) {
      case "exact": return [a, a];
      case "below": return [lo, a - 1n];
      case "above": return [a + 1n, hi];
      case "atmost": return [lo, a];
      case "atleast": return [a, hi];
      case "between": return [a, b];
      default: throw Error("unknown template");
    }
  }
  function matches([op, a, b], x) {
    switch (op) {
      case "exact": return x === a;
      case "below": return x < a;
      case "above": return x > a;
      case "atmost": return x <= a;
      case "atleast": return x >= a;
      case "between": return x >= a && x <= b;
      default: throw Error("unknown template");
    }
  }
  const inside = ([lo, hi], x) => x >= lo && x <= hi;
  const require = (ok, why) => { if (!ok) throw Error(why); };
  const out = { templates: templates.length, templateChecks: 0, admissions: 0,
    accepted: 0, dispatches: 0, i64StrictBoundaryChecks: 0,
    mutationWitnesses: {strictInclusive: 0, overlapAllowed: 0, gapAllowed: 0, unreachableFallbackAllowed: 0}};
  function check(arms, fallback) {
    const intervals = arms.map(t => span(t));
    // Oracle: explicitly count membership of every value; no sorted frontier.
    const empty = arms.some(t => !values.some(x => matches(t, x)));
    const counts = values.map(x => arms.filter(t => matches(t, x)).length);
    const overlap = counts.some(c => c > 1), gap = counts.some(c => c === 0);
    const expected = !empty && !overlap && (fallback ? gap : !gap);
    // Candidate abstraction: widened intervals, ordered frontier, residual arm.
    const ordered = intervals.slice().sort((a, b) => a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0);
    let frontier = low, last = null, seenGap = false, valid = true;
    for (const [lo, hi] of ordered) {
      if (lo < low || hi > high || lo > hi || (last !== null && lo <= last)) { valid = false; break; }
      if (lo > frontier) seenGap = true;
      frontier = hi + 1n;
      last = hi;
    }
    if (frontier <= high) seenGap = true;
    const admitted = valid && (fallback ? seenGap : !seenGap);
    require(admitted === expected, "admission differs from membership oracle");
    out.admissions++;
    if (admitted) {
      out.accepted++;
      for (const x of values) {
        let expectedIndex = arms.findIndex(t => matches(t, x));
        if (expectedIndex < 0) expectedIndex = arms.length;
        // The compiler drops the final guard once coverage has been established.
        const finalIndex = arms.length - (fallback ? 0 : 1);
        let actual = intervals.findIndex((s, i) => i < finalIndex && inside(s, x));
        if (actual < 0) actual = finalIndex;
        require(actual === expectedIndex, "residual dispatch differs from oracle");
        out.dispatches++;
      }
    }
    // Deliberately relax one admission rule at a time.
    if ((!empty && (fallback ? gap : !gap)) !== expected) out.mutationWitnesses.overlapAllowed++;
    if ((!empty && !overlap && (fallback ? gap : true)) !== expected) out.mutationWitnesses.gapAllowed++;
    if ((!empty && !overlap && (fallback ? true : !gap)) !== expected) out.mutationWitnesses.unreachableFallbackAllowed++;
  }
  for (const a of templates) {
    for (const x of values) {
      require(matches(a, x) === inside(span(a), x), "template differs from predicate");
      out.templateChecks++;
      if (a[0] === "below" || a[0] === "above") {
        const mutated = a[0] === "below" ? x <= a[1] : x >= a[1];
        if (mutated !== matches(a, x)) out.mutationWitnesses.strictInclusive++;
      }
    }
    for (const fallback of [false, true]) {
      check([a], fallback);
      for (const b of templates) check([a, b], fallback);
    }
  }
  const min = -(1n << 63n), max = (1n << 63n) - 1n;
  const edges = [min, min + 1n, -1n, 0n, 1n, max - 1n, max];
  for (const a of edges) for (const x of edges) for (const op of ["below", "above"]) {
    require(matches([op, a], x) === inside(span([op, a], min, max), x), "signed i64 edge mismatch");
    out.i64StrictBoundaryChecks++;
  }
  require(out.admissions === 21840 && out.accepted === 2006 && out.dispatches === 16048 &&
    out.templateChecks === 832 && out.i64StrictBoundaryChecks === 98, "coverage regression");
  for (const [name, count] of Object.entries(out.mutationWitnesses)) require(count > 0, `undetected mutation: ${name}`);
  return out;
}
console.log(JSON.stringify(checkNamedRanges()));
