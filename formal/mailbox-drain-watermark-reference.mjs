// Two admitted messages, one drain snapshot; atomic abstract transitions, not Java memory-model refinement.
import assert from 'node:assert/strict';
function explore(mode) {
  const init={admitted:0,committed:0,stage:"idle",signal:false,target:-1,done:false,seen:-1};
  const seen=new Set([JSON.stringify(init)]),q=[[init,[]]];let edges=0,bad=0,first=null;
  while(q.length){const [s,trace]=q.shift();const n=[];const add=(a,p)=>n.push([a,{...s,...p}]);
    if(s.admitted<2)add("admit",{admitted:s.admitted+1});
    if(s.stage==="idle"&&s.committed<s.admitted)add("start",{stage:"running"});
    if(s.stage==="running")add("handler-signal",{stage:"returned",signal:true});
    if(s.stage==="returned")add("commit",{stage:"idle",committed:s.committed+1});
    if(s.target<0&&s.signal)add("request-drain",{target:s.admitted});
    if(s.target>=0&&!s.done&&(s.committed>=s.target||(mode==="handler-signal"&&s.signal)||(mode==="dequeue"&&s.stage!=="idle"&&s.committed+1>=s.target)))add("complete-drain",{done:true,seen:s.committed});
    if(s.done&&s.seen<s.target){bad++;if(!first)first=trace;}
    for(const [a,t] of n){edges++;const k=JSON.stringify(t);if(!seen.has(k)){seen.add(k);q.push([t,[...trace,a]])}}
  }
  return {mode,states:seen.size,edges,violations:bad,first};
}
const results=["reference","handler-signal","dequeue"].map(explore);
assert.equal(results[0].violations,0);
for(const r of results.slice(1))assert.ok(r.violations>0,r.mode);
console.log("MAILBOX_DRAIN_WATERMARK_REFERENCE_PASS",JSON.stringify(results));
