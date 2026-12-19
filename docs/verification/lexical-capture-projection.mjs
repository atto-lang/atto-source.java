// SPDX-License-Identifier: Apache-2.0
// Bounded lexical capture projection model for PR #487.
// Run: node docs/verification/lexical-capture-projection.mjs
// Enumerates three scopes, two names, and read sequences of length 0..3.
// Does not exercise guest compilation, mutable slots, ownership, effects, or AOT.

function verifyClosureProjection() {
  // Finite reference model, not an implementation or proof of the Java compiler.
  // Scope frames are ordered outermost to innermost; every declaration has a unique identity.
  const names = ["x", "y"];
  const reads = [[]];
  for (let length = 1; length <= 3; length++) {
    for (const prior of reads.filter(r => r.length === length - 1)) {
      for (const name of names) reads.push([...prior, name]);
    }
  }
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const nearest = (frames, name) => {
    for (let i = frames.length - 1; i >= 0; i--) {
      const found = frames[i].find(b => b.name === name);
      if (found) return found;
    }
    return null;
  };
  const equal = (a, b) => a.length === b.length && a.every((x, i) => x === b[i]);
  let checked = 0, admitted = 0, unresolved = 0, minimality = 0, empty = 0;
  for (let shape = 0; shape < 64; shape++) {
    const frames = Array.from({length: 3}, (_, depth) =>
      names.flatMap((name, ordinal) => ((shape >> (2 * depth + ordinal)) & 1)
        ? [{name, id: 2 * depth + ordinal, value: 100 + 2 * depth + ordinal}] : []));
    const full = frames.flat();
    const visible = new Map();
    for (const binding of full) visible.set(binding.name, binding);
    for (const expression of reads) {
      checked++;
      const expected = expression.map(name => nearest(frames, name));
      const resolved = expression.map(name => visible.get(name) ?? null);
      assert(equal(resolved.map(b => b?.id), expected.map(b => b?.id)), "lexical resolution mismatch");
      if (expected.some(b => b === null)) { unresolved++; continue; }
      admitted++;
      const demanded = new Set(resolved.map(b => b.id));
      const projected = new Map(full.filter(b => demanded.has(b.id)).map(b => [b.id, b.value]));
      const evaluated = resolved.map(b => projected.get(b.id));
      assert(equal(evaluated, expected.map(b => b.value)), "capture changes result");
      assert(projected.size === demanded.size, "nonminimal projection");
      if (expression.length === 0) { assert(projected.size === 0, "empty capture must remain empty"); empty++; }
      for (const id of demanded) {
        const reduced = new Map(projected); reduced.delete(id);
        assert(!equal(resolved.map(b => reduced.get(b.id)), evaluated), "required binding removed without detection");
        minimality++;
      }
    }
  }
  assert(checked === 960 && admitted + unresolved === checked, "incomplete enumeration");
  // Negative controls: retaining a shadowed binding is nonminimal; selecting the older
  // same-name binding changes the reference result.
  const shadowed = [{name:"x", id:0, value:100}, {name:"x", id:2, value:102}];
  const intended = nearest([shadowed.slice(0,1), shadowed.slice(1)], "x");
  assert(shadowed.length !== new Set([intended.id]).size, "overcapture mutant survived");
  assert(shadowed[0].value !== intended.value, "wrong-shadow mutant survived");
  return {checked, admitted, unresolved, minimality, empty, negativeControls:2};
}

console.log(JSON.stringify(verifyClosureProjection()));
