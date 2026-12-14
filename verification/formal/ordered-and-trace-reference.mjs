import assert from 'node:assert/strict';

// Closed abstract operand outcomes. The trace is a list of original operand IDs.
// This is not a proof of actual compiler lowering or side-effect execution.
const outcomes = ['T', 'F', 'DIV', 'OVF'];
const equal = (a, b) => a.outcome === b.outcome &&
  a.trace.length === b.trace.length && a.trace.every((x, i) => x === b.trace[i]);
function oracle(xs) {
  const stop = xs.findIndex(x => x !== 'T');
  const n = stop < 0 ? xs.length : stop + 1;
  return {outcome: stop < 0 ? 'T' : xs[stop], trace: Array.from({length:n}, (_, i) => i)};
}
function fold(xs, mode = 'normal') {
  let outcome = 'T'; const trace = [];
  for (let i = 0; i < xs.length; i++) {
    if (outcome !== 'T' && mode !== 'eager') break;
    trace.push(i);
    if (outcome === 'T' || mode === 'last') outcome = xs[i];
  }
  if (mode === 'eraseFault' && (outcome === 'DIV' || outcome === 'OVF')) outcome = 'F';
  if (mode === 'dropTrace' && trace.length) trace.shift();
  return {outcome, trace};
}
let cases = 0, splits = 0, leading = 0;
const mutants = {eager:0, eraseFault:0, dropTrace:0};
function check(xs) {
  cases++;
  const want = oracle(xs);
  assert.deepEqual(fold(xs), want);
  for (let k = 0; k <= xs.length; k++) {
    const prefix = fold(xs.slice(0, k));
    const tail = prefix.outcome === 'T' ? fold(xs.slice(k)) : {outcome:prefix.outcome,trace:[]};
    const combined = {outcome:tail.outcome,trace:[...prefix.trace,...tail.trace.map(i => i+k)]};
    assert.deepEqual(combined, want); splits++;
    if (xs.slice(0,k).every(x => x === 'T')) {
      const reduced = fold(xs.slice(k));
      // Only literal/pure true operands may disappear; no claim for effectful true.
      assert.equal(reduced.outcome, want.outcome);
      assert.deepEqual(reduced.trace.map(i => i+k), want.trace.slice(k)); leading++;
    }
  }
  for (const mode of Object.keys(mutants)) if (!equal(fold(xs,mode),want)) mutants[mode]++;
}
function visit(xs, remaining) {
  check(xs);
  if (remaining) for (const v of outcomes) visit([...xs,v],remaining-1);
}
visit([],8);
assert.equal(cases,87381);
assert.equal(splits,757305);
assert.ok(Object.values(mutants).every(n => n > 0));
console.log(JSON.stringify({cases,splits,leading,mutants,scope:'ABSTRACT_TRACE_ONLY'}));
