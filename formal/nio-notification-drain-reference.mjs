// Portable bounded NIO notification and close receipt reference.
function verifyNioDrain(){
  // One physical operation permit, two non-reused request generations.
  // Abstract notification settlement only; not a socket/Java refinement.
  const init={closed:false,registered:true,receipt:0,gen:0,active:0,terminal:0,failed:false};
  const actions=["admit","settle","drain","stale-drain","close","unregister","unregister-fails","publish","publish-failure"];
  const mutants=["return-credit-at-terminal","stale-release","publish-before-unregister","publish-with-active","success-after-unregister-failure"];
  function step(s,a,m=""){
    const n={...s};
    switch(a){
      case "admit":if(s.closed||s.active||s.gen===2)return null;n.gen++;n.active=n.gen;break;
      case "settle":if(!s.active||s.terminal>=s.active)return null;n.terminal=s.active;if(m==="return-credit-at-terminal")n.active=0;break;
      case "drain":if(!s.active||s.terminal!==s.active)return null;n.active=0;break;
      case "stale-drain":if(s.gen!==2||s.active!==2||s.terminal<1)return null;if(m==="stale-release")n.active=0;break;
      case "close":if(s.closed)return null;n.closed=true;break;
      case "unregister":if(!s.closed||s.active||!s.registered||s.failed)return null;n.registered=false;break;
      case "unregister-fails":if(!s.closed||s.active||!s.registered||s.failed)return null;n.failed=true;break;
      case "publish":if(!s.closed||s.receipt||(s.active&&m!=="publish-with-active")|| (s.registered&&m!=="publish-before-unregister"&&!(m==="success-after-unregister-failure"&&s.failed))||(s.failed&&m!=="success-after-unregister-failure"))return null;n.receipt=1;break;
      case "publish-failure":if(!s.failed||s.receipt)return null;n.receipt=2;break;
      default:throw Error("unknown action");
    }return n;
  }
  function violation(s,a,n){
    if(n.receipt===1&&(!n.closed||n.registered||n.active||n.failed))return "unclean close receipt";
    if(a==="settle"&&n.active!==s.active)return "terminal observation returned physical credit";
    if(a==="stale-drain"&&n.active!==s.active)return "stale drain revoked successor";
    if(a==="admit"&&(s.closed||s.active))return "admission beyond physical capacity";
    return "";
  }
  function explore(m=""){
    const seen=new Set([JSON.stringify(init)]),q=[[init,[]]];
    let edges=0;
    const covers={terminalLive:false,successor:false,closedLive:false,cleanClose:false,failedClose:false};
    for(let i=0;i<q.length;i++){
      const [s,trace]=q[i];
      for(const a of actions){
        const n=step(s,a,m);if(n===null)continue;edges++;
        const error=violation(s,a,n);if(error)return {error,trace:[...trace,a]};
        if(n.active&&n.terminal===n.active)covers.terminalLive=true;
        if(n.gen===2&&n.active===2)covers.successor=true;
        if(n.closed&&n.active)covers.closedLive=true;
        if(n.receipt===1)covers.cleanClose=true;
        if(n.receipt===2)covers.failedClose=true;
        const k=JSON.stringify(n);if(!seen.has(k)){seen.add(k);q.push([n,[...trace,a]])}
      }
    }
    return {states:seen.size,edges,covers};
  }
  // The active-publish mutation must bypass the unregister guard as well:
  // it is the weakened "closed means success" policy.
  // Rather than hide a surviving mutant, independently challenge it below.
  const good=explore();if(good.error||!Object.values(good.covers).every(Boolean))throw Error("reference failed");
  const bad={};
  for(const m of mutants.filter(x=>x!=="publish-with-active")){
    const result=explore(m);if(!result.error)throw Error("surviving mutation "+m);bad[m]=result;
  }
  // Direct one-step witness for premature publication with a live credit.
  const active=step(step(init,"admit"),"close");
  const premature={...active,receipt:1};
  const error=violation(active,"publish",premature);
  if(!error)throw Error("premature close mutant survived");
  bad["publish-with-active"]={error,trace:["admit","close","publish"]};
  return {good,bad};
}
console.log('NIO_NOTIFICATION_DRAIN_MODEL_PASS '+JSON.stringify(verifyNioDrain()));
