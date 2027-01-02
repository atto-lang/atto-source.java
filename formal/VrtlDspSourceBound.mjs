import {readFileSync,writeFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
const input=readFileSync(process.argv[2]);
assert.equal(createHash('sha1').update(`blob ${input.length}\0`).update(input).digest('hex'),'3a4c34e49784e5105dc9f712a5fd7aa3d5153da1');
const src=new TextDecoder('utf-8',{fatal:true}).decode(input);
const body=src.match(/^pub fnc vrtl_dsp_quotient\(int magnitude, int count\): int \{\n([\s\S]*?)^\}/m)?.[1];
assert.ok(body);
const lines=body.trim().split('\n').map(s=>s.trim());
assert.deepEqual(lines.slice(0,3),['if count < 1 || count > 65536 then return -9223372036854775807; fi','if magnitude < 0 || magnitude > count * 32768 then return -9223372036854775807; fi','let int q = 0;']);
assert.equal(lines.at(-1),'return q;');
const bits=lines.slice(3,-1).map(line=>{const m=line.match(/^if \(q \+ ([1-9][0-9]*)\) \* count <= magnitude then set q <- q \+ ([1-9][0-9]*); fi$/);assert.ok(m,line);assert.equal(m[1],m[2]);return Number(m[1]);});
assert.deepEqual(bits,Array.from({length:16},(_,i)=>2**(15-i)));
let smt=`; Exact fixture SHA and strictly matched source syntax checked by generator.\n; Proof of the mathematical branch semantics, not compiler refinement.\n(set-logic QF_NIA)\n(set-option :timeout 3000)\n(declare-const n Int)\n(declare-const m Int)\n(declare-const q Int)\n(declare-const p Int)\n(declare-const r Int)\n`;
let expected=[];
function check(assumptions,violation,status='unsat'){smt+=`(push)\n(assert ${assumptions})\n(assert ${violation})\n(check-sat)\n(pop)\n`;expected.push(status);}
check('(and (<= 1 n) (<= n 65536) (<= 0 m) (<= m (* 32768 n)))','(not (and (= (* 0 n) 0) (< m (* 65536 n))))');
for(const k of bits){
  // Decompose nonlinear scaling and branch equivalence from the linear residual proof.
  check('(= p (* q n))',`(not (= (* (+ q ${k}) n) (+ p (* ${k} n))))`);
  check('(and (= (+ p r) m))',`(not (= (<= (+ p (* ${k} n)) m) (>= r (* ${k} n))))`);
  check(`(and (<= 1 n) (<= n 65536) (<= 0 r) (< r (* ${2*k} n)) (<= 0 q) (<= q ${65536-2*k}) (<= 0 p) (= (+ p r) m))`, `(not (let ((take (<= (+ p (* ${k} n)) m))) (let ((rn (ite take (- r (* ${k} n)) r)) (pn (ite take (+ p (* ${k} n)) p)) (qn (ite take (+ q ${k}) q))) (and (<= 0 rn) (< rn (* ${k} n)) (= (+ pn rn) m) (<= 0 qn) (<= qn ${65536-k}) (<= 0 pn)))))`);
  check(`(and (<= 1 n) (<= n 65536) (<= 0 q) (<= q ${65536-2*k}))`,`(not (and (<= 0 (* (+ q ${k}) n)) (<= (* (+ q ${k}) n) 9223372036854775807)))`);
}
check('(and (<= 1 n) (<= n 65536) (= p (* q n)) (= m (+ p r)) (<= 0 r) (< r n))','(not (and (<= (* q n) m) (< m (* (+ q 1) n))))');
// Mutation witness: omitting the first bit yields a residual beyond all remaining bits.
check('(and (= n 1) (= m 32768) (= p 0))','(>= (- m p) (* 32768 n))','sat');
// Mutation witness: using strict < instead of <= loses exact equality.
check('(and (= n 1) (= q 0) (= m 1))','(and (<= (* (+ q 1) n) m) (not (< (* (+ q 1) n) m)))','sat');
writeFileSync(process.argv[3],smt);writeFileSync(process.argv[4],expected.join('\n')+'\n');
console.log(`SOURCE_GUARD=PASS stages=${bits.length} obligations=${expected.length}`);
