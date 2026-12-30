// Bounded abstract fanout protocol, not a refinement of any backend.
// Atomic transitions; admission fence and explicit revocation receipt assumed.
import assert from 'node:assert/strict';
const P=0,C=1,R=2,E=3,S=4,X=5;
const names=['pending','cancel-claimed','revoked','failed','committed','cleanup-failed'];
// cause: 0 none, 1 child failure, 2 caller cancel; receipt: 0 none,
// 1 success, 2 failure, 3 cancellation, 4 quarantine.
function explore(n,mutation='none') {
  const initial={c:Array(n).fill(P),cause:0,receipt:0};
  const key=s=>`${s.c.join('')}:${s.cause}:${s.receipt}`;
  const q=[{s:initial,trace:[]}], seen=new Set([key(initial)]);
  let transitions=0, terminal=0, deadlocks=0, violations=0, counterexample=null;
  const outcomes=new Set(); let partial=false, multiCleanupFault=false;
  function successors(s) {
    if(s.receipt) return [];
    const out=[];
    const add=(label,c=s.c,cause=s.cause,receipt=s.receipt)=>out.push([label,{c,cause,receipt}]);
    const child=(i,v,label,cause=s.cause)=>{const c=s.c.slice();c[i]=v;add(`${label} ${i}`,c,cause);};
    if(!s.cause) add('caller cancellation',s.c,2);
    for(let i=0;i<n;i++) {
      if(s.c[i]===P) {
        if(!s.cause || mutation==='no-admission-fence') child(i,S,'commit');
        if(!s.cause) child(i,E,'failure',1);
        if(s.cause) child(i,C,'claim cancellation');
      } else if(s.c[i]===C) {
        child(i,R,'finish revocation');child(i,X,'revocation fails');
      }
    }
    if(!s.cause && s.c.every(x=>x===S)) add('success receipt',s.c,0,1);
    const ready=s.c.every(x=>[R,E,S,X].includes(x) || (mutation==='early-receipt'&&x===C));
    if(s.cause && ready) add('abort receipt',s.c,s.cause,s.c.includes(X)&&mutation!=='hide-cleanup-fault'?4:s.cause===1?2:3);
    return out;
  }
  function invariant(s) {
    if(s.receipt===1) return s.cause===0&&s.c.every(x=>x===S);
    if(s.receipt===2||s.receipt===3) return s.cause===s.receipt-1&&s.c.every(x=>[R,E,S].includes(x));
    if(s.receipt===4) return s.cause!==0&&s.c.includes(X)&&s.c.every(x=>[R,E,S,X].includes(x));
    return true;
  }
  for(let pos=0;pos<q.length;pos++) {
    const {s,trace}=q[pos];
    if(!invariant(s)) {violations++;counterexample??=trace;}
    if(s.receipt) {terminal++;outcomes.add(s.receipt);partial ||= s.c.includes(S)&&s.c.includes(R);multiCleanupFault ||= s.receipt===4&&s.c.filter(x=>x===X).length>=2;}
    const next=successors(s);
    if(!s.receipt&&!next.length) deadlocks++;
    for(const [action,t] of next) {
      transitions++;
      // No new admission after the abstract abort fence; committed items immutable.
      if(s.cause&&s.c.some((x,i)=>x===P&&t.c[i]===S)) {violations++;counterexample??=[...trace,action];}
      assert.ok(s.c.every((x,i)=>x!==S||t.c[i]===S));
      // Rank decreases on each nonterminal step (no cycles in this abstraction).
      const rank=v=>v.c.reduce((sum,x)=>sum+(x===P?2:x===C?1:0),0)+Number(!v.cause)+Number(!v.receipt);
      assert.ok(rank(t)<rank(s),`nondecreasing rank: ${action}`);
      const k=key(t);if(!seen.has(k)){seen.add(k);q.push({s:t,trace:[...trace,action]});}
    }
  }
  return {n,mutation,states:seen.size,transitions,terminal,deadlocks,violations,counterexample,outcomes:[...outcomes].sort(),partial,multiCleanupFault};
}
for(const n of [2,3,4]) {
  const r=explore(n);assert.equal(r.violations,0);assert.equal(r.deadlocks,0);assert.deepEqual(r.outcomes,[1,2,3,4]);assert.ok(r.partial);assert.ok(r.multiCleanupFault);console.log(JSON.stringify(r));
}
for(const mutation of ['early-receipt','hide-cleanup-fault','no-admission-fence']) {
  const r=explore(3,mutation);assert.ok(r.violations>0);assert.ok(r.counterexample);console.log(JSON.stringify(r));
}
console.log('ATTO_RELIABLE_FANOUT_MODEL_V2_PASS');
