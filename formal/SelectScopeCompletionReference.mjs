import assert from 'node:assert/strict';
// Reference contract only: no compiler, guest, runtime, or memory-model proof.
const frames = ['caller', 'lambda', 'value-select', 'do-select'];
function target(stack, mutant = false) {
  return [...stack].reverse().find(f => mutant || f !== 'do-select');
}
let scopes = 0, scopeMutants = 0;
function visit(stack, depth) {
  const expected = stack.filter(f => f !== 'do-select').at(-1);
  assert.equal(target(stack), expected);
  if (target(stack, true) !== expected) scopeMutants++;
  scopes++;
  if (depth) for (const f of frames.slice(1)) visit([...stack, f], depth - 1);
}
visit(['caller'], 6);
// A selected arm's tracked Future publishes only after body and cleanup.
const events = ['commit', 'return', 'raise', 'cancel', 'cleanup', 'publish'];
function step(s, e, mutant = false) {
  if (s.published) return s;
  if (e === 'commit' && !s.winner && !s.outcome) return {...s, winner: true};
  if (e === 'cancel' && !s.outcome) return {...s, outcome: 'cancel'};
  if ((e === 'return' || e === 'raise') && s.winner && !s.outcome)
    return {...s, outcome: e};
  if (e === 'cleanup' && s.outcome && !s.cleaned) return {...s, cleaned: true};
  if (e === 'publish' && s.outcome && (s.cleaned || mutant)) return {...s, published: true};
  return s;
}
let transitions = 0, earlyMutants = 0;
const initial = {winner: false, outcome: '', cleaned: false, published: false};
const seen = new Set();
function explore(s) {
  const key = JSON.stringify(s);
  if (seen.has(key)) return;
  seen.add(key);
  assert.ok(!s.published || (s.cleaned && s.outcome));
  assert.ok(!['return', 'raise'].includes(s.outcome) || s.winner);
  for (const e of events) {
    const next = step(s, e);
    if (s.published) assert.deepEqual(next, s);
    const bad = step(s, e, true);
    if (bad.published && !bad.cleaned) earlyMutants++;
    transitions++;
    explore(next);
  }
}
explore(initial);
assert.equal(scopes, 1093);
assert.ok(scopeMutants > 0 && earlyMutants > 0);
for (const outcome of ['return', 'raise', 'cancel'])
  assert.ok([...seen].some(k => { const s = JSON.parse(k); return s.outcome === outcome && s.published; }));
console.log(JSON.stringify({scopes, scopeMutants, states: seen.size, transitions, earlyMutants}));
