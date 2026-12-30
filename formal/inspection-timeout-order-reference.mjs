// Abstract queued-timeout publication and CONTROL-credit model. Not Java refinement.
// One old queued request and one successor, no running capture or transport rejection.
function audit() {
  const initial={phase:0,grant:1,oldReleased:false,slot:1,published:false,newSlot:0};
  function successors(s,mutant){
    const out=[];
    function add(name,patch){out.push([name,{...s,...patch}]);}
    if(s.phase===0) add("timeout-claims",{phase:2});
    if(s.phase===2&&!s.oldReleased){
      add("timer-releases-grant",{grant:0,oldReleased:true,...(mutant==="early-slot"?{slot:0}:{})});
    }
    if(s.phase!==0&&!s.published&&(s.oldReleased||mutant==="publish-first"))
      add("publish-timeout",{published:true});
    if(s.phase===2) {
      add("drain-old-control",{phase:3,slot:0,oldReleased:true,
        grant:s.oldReleased&&mutant!=="double-release"?s.grant:0});
    }
    if(s.published&&s.grant===0&&s.newSlot===0)
      add("reuse-grant",{grant:2,newSlot:1});
    return out;
  }
  function violation(s) {
    if(s.published&&!s.oldReleased)return "timeout visible before retirement";
    if(s.phase!==3&&s.slot!==1)return "undrained CONTROL lost its credit";
    if(s.newSlot===1&&s.grant!==2)return "old request revoked successor grant";
    return null;
  }
  function explore(mutant){
    const work=[[initial,[]]],seen=new Set([JSON.stringify(initial)]);
    let edges=0;
    for(let i=0;i<work.length;i++){
      const [s,trace]=work[i];
      const error=violation(s);
      if(error)return {states:seen.size,edges,error,trace};
      for(const [op,n] of successors(s,mutant)){
        edges++;
        const key=JSON.stringify(n);
        if(!seen.has(key)){seen.add(key);work.push([n,[...trace,op]]);}
      }
    }
    if(!work.some(([s])=>s.phase===3&&s.newSlot===1))throw Error("vacuous successor admission");
    return {states:seen.size,edges};
  }
  const good=explore("");
  if(good.error)throw Error(JSON.stringify(good));
  const controls=Object.fromEntries(["publish-first","early-slot","double-release"].map(m=>[m,explore(m)]));
  if(Object.values(controls).some(r=>!r.error))throw Error("surviving mutation");
  return {good,controls};
}
console.log('INSPECTION_TIMEOUT_ORDER_PASS '+JSON.stringify(audit()));
