// Backend-independent reference model for task/arena lifetime accounting.
// Two tasks, two arenas. Successful admission is abstractly atomic.
// Failed release retains the accounting receipt for a later retry.
// Not a Java/FFM implementation, memory-ordering or scheduler proof.
import assert from 'node:assert/strict';

const N = 2;
const initial = { tasks: [0, 0], arenas: [0, 0], pins: [0, 0, 0, 0] };
// tasks: 0 absent, 1 active, 2 retiring, 3 retired
// arenas: 0 absent, 1 open, 2 retirement requested, 3 retired
const key = s => JSON.stringify(s);
const index = (t, a) => t * N + a;
const next = (s) => {
  const out = [];
  const step = (label, edit) => {
    const v = structuredClone(s);
    edit(v);
    out.push([label, v]);
  };
  for (let t = 0; t < N; t++) {
    if (s.tasks[t] === 0 && !s.arenas.includes(2) && !s.arenas.includes(3)) {
      step('admit task', v => {
        v.tasks[t] = 1;
        for (let a = 0; a < N; a++)
          if (v.arenas[a] === 1) v.pins[index(t, a)] = 1;
      });
    }
    if (s.tasks[t] === 1) step('begin task retirement', v => { v.tasks[t] = 2; });
    if (s.tasks[t] === 2) {
      for (let a = 0; a < N; a++) {
        if (s.pins[index(t, a)] === 1) {
          step('release succeeds', v => { v.pins[index(t, a)] = 0; });
          step('release fails; receipt retained', () => {});
        }
      }
      if (s.pins.slice(t * N, (t + 1) * N).every(p => p === 0))
        step('finish task retirement', v => { v.tasks[t] = 3; });
    }
  }
  for (let a = 0; a < N; a++) {
    if (s.arenas[a] === 0 && !s.tasks.includes(2)) {
      step('admit arena', v => {
        v.arenas[a] = 1;
        for (let t = 0; t < N; t++)
          if (v.tasks[t] === 1) v.pins[index(t, a)] = 1;
      });
    }
    if (s.arenas[a] === 1) step('request arena retirement', v => { v.arenas[a] = 2; });
    if (s.arenas[a] === 2 && s.tasks.every((_, t) => s.pins[index(t, a)] === 0))
      step('finish arena retirement', v => { v.arenas[a] = 3; });
  }
  return out;
};
function invariant(s) {
  for (let t = 0; t < N; t++) for (let a = 0; a < N; a++) {
    const pin = s.pins[index(t, a)];
    if (s.tasks[t] === 1 && (s.arenas[a] === 1 || s.arenas[a] === 2)) assert.equal(pin, 1);
    if (s.tasks[t] === 0 || s.tasks[t] === 3 || s.arenas[a] === 0 || s.arenas[a] === 3)
      assert.equal(pin, 0);
  }
}
const seen = new Map([[key(initial), initial]]);
const queue = [initial];
let edges = 0, retryEdges = 0, admissionEdges = 0;
for (let i = 0; i < queue.length; i++) {
  const s = queue[i];
  invariant(s);
  for (const [label, v] of next(s)) {
    edges++;
    invariant(v);
    if (label === 'release fails; receipt retained') {
      retryEdges++;
      assert.deepEqual(v, s);
    }
    if (label === 'admit task' || label === 'admit arena') admissionEdges++;
    if (!seen.has(key(v))) { seen.set(key(v), v); queue.push(v); }
  }
}
assert.ok(retryEdges > 0);
assert.ok(admissionEdges > 0);
assert.ok(queue.some(s => s.tasks.every(t => t === 3) && s.arenas.every(a => a === 3)));
console.log(JSON.stringify({states: seen.size, edges, retryEdges, admissionEdges, invariantViolations: 0}));
