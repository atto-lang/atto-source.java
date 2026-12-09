// Bounded abstract Record field identity model, not a production parser.
import assert from 'node:assert/strict';
const keys=['x','y','X','x y'];
const sequences=[[]];
for(let n=1;n<=3;n++) for(const p of sequences.filter(s=>s.length===n-1)) for(const k of keys) sequences.push([...p,k]);
const distinct=s=>s.every((k,i)=>s.indexOf(k)===i);
const check=(a,b)=>new Set(a).size===a.length&&new Set(b).size===b.length;
let cases=0,global=0,fold=0,trim=0;
for(const a of sequences) for(const b of sequences){
  const expected=distinct(a)&&distinct(b);
  assert.equal(check(a,b),expected);
  if((new Set([...a,...b]).size===a.length+b.length)!==expected)global++;
  if(check(a.map(k=>k.toLowerCase()),b.map(k=>k.toLowerCase()))!==expected)fold++;
  if(check(a.map(k=>k.split(' ')[0]),b.map(k=>k.split(' ')[0]))!==expected)trim++;
  cases++;
}
assert.ok(global>0&&fold>0&&trim>0);
assert.equal(cases,7225);
console.log(JSON.stringify({cases,global,fold,trim}));
