// Bounded reference model: queued inspection timeout only, not Java implementation refinement.
import assert from 'node:assert/strict';
function explore(mode) {
  const init={cancel:false,drain:false,retired:false,slot:1,published:false,owner:"A",second:false,oldReleaseCount:0};
  const key=s=>JSON.stringify(s);
  const seen=new Set([key(init)]), todo=[[init,[]]], bad=[];
  let edges=0, terminals=0;
  while(todo.length){
    const [s,trace]=todo.shift();
    const next=[];
    const add=(name,changes)=>next.push([name,{...s,...changes}]);
    if(!s.cancel) add("claim-queued-timeout",{cancel:true});
    if(s.cancel&&!s.retired) add("retire-old-grant",{retired:true,owner:"none",oldReleaseCount:s.oldReleaseCount+1});
    if(s.cancel&&!s.drain) add("old-control-enters-cancelled-drain",{drain:true});
    if(s.drain&&s.slot&&s.retired) add("release-old-slot",{slot:0});
    if(s.cancel&&!s.published&&(s.retired||mode==="early-publication")) add("publish-timeout",{published:true});
    if(s.published&&!s.second&&s.owner==="none") add("admit-new-request",{owner:"B",second:true});
    if(mode==="stale-clear"&&s.drain&&s.slot&&s.retired&&s.second&&s.owner==="B") add("old-drain-clears-new-grant",{owner:"none",oldReleaseCount:s.oldReleaseCount+1});
    if(mode==="early-credit"&&s.cancel&&!s.drain&&s.slot) add("release-credit-before-drain",{slot:0});
    const violations=[];
    if(s.published&&!s.retired)violations.push("publication-before-retirement");
    if(!s.drain&&s.slot!==1)violations.push("credit-before-drain");
    if(s.second&&s.owner!=="B")violations.push("stale-grant-release");
    if(s.oldReleaseCount>1)violations.push("duplicate-retirement");
    if(violations.length)bad.push({trace,violations});
    if(!next.length)terminals++;
    for(const [action,t] of next){edges++;const k=key(t);if(!seen.has(k)){seen.add(k);todo.push([t,[...trace,action]])}}
  }
  return {mode,states:seen.size,edges,terminals,violations:bad.length,first:bad[0]??null};
}
const results=["reference","early-publication","stale-clear","early-credit"].map(explore);
assert.equal(results[0].violations,0);
for (const r of results.slice(1)) assert.ok(r.violations>0,r.mode);
console.log("QUEUED_INSPECTION_REFERENCE_PASS",JSON.stringify(results));
