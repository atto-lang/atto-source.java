// Bounded reference model for coordinator publication, not Java implementation refinement.
// cancel intent, deferred request installation, hook entry, abort completion,
// outcome readiness, drain and publication are independently scheduled.
import assert from 'node:assert/strict';
const initial={intent:0,request:0,hook:0,abort:0,outcome:0,drain:0,error:0,published:0};
// outcome: 1 success, 2 child failure; abort: 1 active, 2 completed.
// published: 1 success, 2 failure, 3 cancellation, 4 cleanup failure.
const key=s=>Object.values(s).join(',');
function steps(s,variant){
  if(s.published)return [];
  const out=[];const add=(label,patch)=>out.push([label,{...s,...patch}]);
  if(!s.intent)add('cancel admission',{intent:1});
  if(s.intent&&!s.request)add('install deferred cancellation',{request:1});
  if(s.request&&!s.hook)add('enter cancel hook',{hook:1,abort:s.abort||1});
  if(!s.outcome){add('all success observed',{outcome:1});add('child failure observed',{outcome:2,abort:s.abort||1});}
  if(s.outcome&&!s.drain)add('all child drains arrive',{drain:1});
  if(s.abort===1){add('abort loop returns',{abort:2});add('abort loop throws late',{abort:2,error:1});}
  const ready=s.outcome&&s.drain;
  const gate=(!s.intent||(s.hook&&s.abort===2))&&(s.outcome!==2||s.abort===2);
  const allow=variant==='fixed'?gate:variant==='no-hook'?(!s.intent||s.abort===2)&&(s.outcome!==2||s.abort===2):variant==='no-abort'?(!s.intent||s.hook):true;
  if(ready&&allow){
    // A publication claim prevents any later cancellation admission.
    const published=s.error?4:s.request?3:s.outcome===2?2:1;
    add('publish terminal receipt',{published});
  }
  return out;
}
function bad(s){
  if(!s.published)return null;
  if(!s.outcome||!s.drain)return 'premature drain';
  if(s.intent&&(!s.request||!s.hook))return 'publication before deferred authority installed';
  if((s.intent||s.outcome===2)&&s.abort!==2)return 'publication before abort pass finished';
  if(s.error&&s.published!==4)return 'cleanup failure lost';
  if(s.intent&&!s.error&&s.published!==3)return 'accepted cancellation overwritten';
  return null;
}
function explore(variant){
  const q=[{s:initial,trace:[]}],seen=new Set([key(initial)]);let edges=0,terminal=0,first=null;const receipts=new Set();
  for(let j=0;j<q.length;j++){
    const {s,trace}=q[j];if(s.published){terminal++;receipts.add(s.published);}
    const violation=bad(s);if(violation&&!first)first={violation,trace,state:s};
    const next=steps(s,variant);if(!s.published)assert(next.length>0,'nonterminal deadlock');
    for(const [label,t] of next){edges++;if(!seen.has(key(t))){seen.add(key(t));q.push({s:t,trace:[...trace,label]});}}
  }
  return {variant,states:seen.size,edges,terminal,receipts:[...receipts].sort(),first};
}
const fixed=explore('fixed');assert.equal(fixed.first,null);assert.deepEqual(fixed.receipts,[1,2,3,4]);
for(const v of ['legacy','no-hook','no-abort']){const r=explore(v);assert.ok(r.first,`${v} mutation must fail`);console.log(JSON.stringify(r));}
console.log(JSON.stringify(fixed));
