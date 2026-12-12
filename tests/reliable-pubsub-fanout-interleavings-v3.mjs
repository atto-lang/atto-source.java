// Abstract finite-state fanout specification. No Java/runtime refinement claim.
// Child settlement and aggregate notification are independent; abort fence is
// an atomic abstract operation, not a claim about existing runtime primitives.
import assert from 'node:assert/strict';
const P=0,C=1,R=2,E=3,S=4,X=5;
const NONE=0,FAIL=1,CALLER=2,CHILD_CANCEL=3;
const OK=1,ERROR=2,CANCEL=3,QUARANTINE=4;
const settled=x=>[R,E,S,X].includes(x);
const rank=s=>s.c.reduce((a,x)=>a+(x===P?2:x===C?1:0),0)+Number(!s.cause)+Number(!s.receipt);
function explore(n,mut='none') {
  const init={c:Array(n).fill(P),cause:NONE,primary:-1,receipt:0};
  const key=s=>`${s.c.join('')}/${s.cause}/${s.primary}/${s.receipt}`;
  const seen=new Set([key(init)]),q=[{s:init,trace:[]}];
  let transitions=0,violations=0,deadlocks=0,terminals=0,first=null;
  const reach=new Set();
  const bad=(trace)=>{violations++;first??=trace;};
  for(let j=0;j<q.length;j++){
    const {s,trace}=q[j];
    if(s.cause===FAIL)assert.equal(s.c[s.primary],E);
    if(s.cause===CHILD_CANCEL)assert.ok([C,R,X].includes(s.c[s.primary]));
    if(s.receipt){
      terminals++;
      if(s.receipt===OK){if(s.cause||!s.c.every(x=>x===S))bad(trace);}
      else if(!s.cause||!s.c.every(settled)||((s.receipt===QUARANTINE)!==s.c.includes(X))||(s.receipt!==QUARANTINE&&s.receipt!==(s.cause===FAIL?ERROR:CANCEL)))bad(trace);
      if(s.cause===FAIL&&s.c.includes(S)&&s.c.includes(R))reach.add('partial-failure');
      if(s.cause===CHILD_CANCEL&&s.receipt===CANCEL)reach.add('independent-child-cancel');
      if(s.cause===FAIL&&s.c.filter(x=>x===E).length>=2)reach.add('competing-failures');
      if(s.cause===CALLER&&s.c.every(x=>x===S))reach.add('cancel-after-all-commits');
      if(s.receipt===QUARANTINE&&s.c.filter(x=>x===X).length>=2)reach.add('multiple-revoker-faults');
      continue;
    }
    const out=[];
    const add=(label,t)=>out.push([label,t]);
    const child=(i,v,label)=>{const c=s.c.slice();c[i]=v;add(`${label} ${i}`,{...s,c});};
    const cause=(v,i,label)=>add(label,{...s,cause:v,primary:i});
    if(!s.cause){
      cause(CALLER,-1,'caller establishes abort fence');
      for(let i=0;i<n;i++){
        if(s.c[i]===E)cause(FAIL,i,`observe child failure ${i}`);
        if([C,R,X].includes(s.c[i]))cause(CHILD_CANCEL,i,`observe child cancellation ${i}`);
      }
    }
    for(let i=0;i<n;i++){
      if(s.c[i]===P){
        // Cancellation and failure may physically occur before the aggregate observes them.
        child(i,C,'claim cancellation');child(i,E,'child failure');
        if(!s.cause||mut==='missing-fence')child(i,S,'commit');
      }else if(s.c[i]===C){child(i,R,'revocation completes');child(i,X,'revocation fails');}
    }
    if(!s.cause&&s.c.every(x=>x===S))add('success receipt',{...s,receipt:OK});
    if(s.cause&&s.c.every(x=>settled(x)||(mut==='early-receipt'&&x===C))){
      const receipt=s.c.includes(X)&&mut!=='hidden-fault'?QUARANTINE:s.cause===FAIL?ERROR:CANCEL;
      add('abort receipt',{...s,receipt});
    }
    if(!out.length)deadlocks++;
    for(const [label,t] of out){
      transitions++;
      const nextTrace=[...trace,label];
      if(s.cause&&s.c.some((x,i)=>x===P&&t.c[i]===S))bad(nextTrace);
      assert.ok(s.c.every((x,i)=>!settled(x)||x===t.c[i]),'terminal child changed');
      assert.ok(!s.cause||(s.cause===t.cause&&s.primary===t.primary),'primary changed');
      assert.ok(rank(t)<rank(s),'nondecreasing rank');
      const k=key(t);if(!seen.has(k)){seen.add(k);q.push({s:t,trace:nextTrace});}
    }
  }
  return {n,mutation:mut,states:seen.size,transitions,terminals,deadlocks,violations,reach:[...reach].sort(),counterexample:first};
}
for(const n of [2,3,4]){
  const r=explore(n);assert.equal(r.violations,0);assert.equal(r.deadlocks,0);
  for(const label of ['independent-child-cancel','competing-failures','cancel-after-all-commits','multiple-revoker-faults'])assert.ok(r.reach.includes(label),label);
  if(n>=3)assert.ok(r.reach.includes('partial-failure'));
  console.log(JSON.stringify(r));
}
for(const mutation of ['early-receipt','hidden-fault','missing-fence']){
  const r=explore(3,mutation);assert.ok(r.violations>0);assert.ok(r.counterexample);console.log(JSON.stringify(r));
}
console.log('ATTO_FANOUT_INTERLEAVINGS_V3_PASS');
