// Sequential interleavings of two registration publications and aggregate termination.
// Reference only: atomic terminal sweep of published handles, independent post-publication check.
// Does not prove native carriers, Java memory ordering, callback bodies or full combinator semantics.
// Historical #517 revokes borrowed producers; that behavior is a deliberately rejected mutation.
function verify(mode="correct"){
  // Each slot: 0 unregistered, 1 installed unpublished, 2 published
  // awaiting postcheck, 3 checked; live mask represents attached callbacks.
  const initial={terminal:0,phase:[0,0],live:0,revoked:0};
  const key=s=>JSON.stringify(s);
  const queue=[initial], seen=new Set([key(initial)]);
  let edges=0,late=0,terminalStates=0,violation=null;
  for(let k=0;k<queue.length;k++){
    const s=queue[k];
    if(s.revoked || (s.terminal && s.phase.every(p=>p===3) && s.live)){
      violation=s;break;
    }
    if(s.terminal)terminalStates++;
    const next=[];
    if(!s.terminal){
      for(const t of [1,2,3])next.push({...s,terminal:t,live:s.live & s.phase.reduce((a,p,i)=>p===1?a|(1<<i):a,0),revoked:mode==="cancel-borrowed"&&t===3?3:0});
    }
    for(let i=0;i<2;i++){
      const bit=1<<i,p=s.phase[i];
      if(p===3)continue;
      const phase=s.phase.slice();phase[i]++;
      let live=s.live;
      if(p===0)live|=bit;
      if(p===2&&s.terminal&&mode!=="omit-postcheck"){live&=~bit;late++;}
      next.push({...s,phase,live});
    }
    for(const n of next){edges++;const h=key(n);if(!seen.has(h)){seen.add(h);queue.push(n);}}
  }
  return {states:seen.size,edges,late,terminalStates,violation};
}
const good=verify(), revoke=verify("cancel-borrowed"), leak=verify("omit-postcheck");
if(good.violation || !good.late || !good.terminalStates || !revoke.violation || !leak.violation) throw Error("model controls failed");
console.log(JSON.stringify({good,revoke,leak}));
console.log("FUTURE_OBSERVER_REFERENCE_ONLY_PASS mutations=2");
