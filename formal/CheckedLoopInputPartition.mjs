// Independent reference for the fixed checked-loop qualification guest.
// This validates the arithmetic oracle, not generated code or allocation.
import assert from 'node:assert/strict';

function stepwise(x) {
  let a = 0, b = 0;
  for (let i = 0; i < 128; i += 2) if (i < x) a += i;
  for (let i = 63; i >= 0; i -= 2) {
    b += i;
    if (i === x) break;
  }
  return a + b;
}

function closed(x) {
  const n = Math.min(64, Math.max(0, Math.ceil(x / 2)));
  // On an odd hit, t = 33-n and the two triangular sums cancel.
  if (x >= 1 && x <= 63 && x % 2 === 1) return 1023 + n;
  return n * (n - 1) + 1024;
}

// All comparisons in the reference involve constants in 0..127.
// x <= 0 and x >= 127 each have constant control traces;
// every intervening integer is represented individually.
const reps = Array.from({length: 128}, (_, i) => i);
let min = Infinity, max = -Infinity;
for (const x of reps) {
  const v = stepwise(x);
  assert.equal(v, closed(x));
  min = Math.min(min, v);
  max = Math.max(max, v);
}
assert.equal(min, 1024);
assert.equal(max, 5056);
const edges = [-2147483648, -2147483647, -65536, -32769,
  32768, 65536, 2147483646, 2147483647];
for (let x = -32768; x <= 32767; ++x) assert.equal(stepwise(x), closed(x));
for (const x of edges) assert.equal(stepwise(x), closed(x));

const calls = 1n << 20n;
assert.equal(BigInt(min) * calls, 1073741824n);
assert.equal(BigInt(max) * calls, 5301600256n);
assert(BigInt(max) * calls < (1n << 63n) - 1n);
assert(BigInt(max) * calls > (1n << 31n) - 1n);

// Mutation controls: inclusive comparison, removed early exit, and an
// off-by-one in the odd-hit cancellation formula must be distinguishable.
const mutants = [
  x => {
    let a = 0;
    for (let i = 0; i < 128; i += 2) if (i <= x) a += i;
    const n = Math.min(64, Math.max(0, Math.ceil(x / 2)));
    return closed(x) - n * (n - 1) + a;
  },
  x => {
    const n = Math.min(64, Math.max(0, Math.ceil(x / 2)));
    return n * (n - 1) + 1024;
  },
  x => closed(x) + (x >= 1 && x <= 63 && x % 2 === 1 ? 1 : 0)
];
const detected = mutants.map(m => reps.filter(x => m(x) !== stepwise(x)).length);
assert(detected.every(n => n > 0));
console.log('checked-loop input partition: 128 classes; 65544 vectors; ' +
  'range=1024..5056; checksum=1073741824..5301600256; mutant mismatches=' +
  detected.join(','));
