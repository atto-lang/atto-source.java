// Bounded executable abstract model for #492 / #563 recovery.
// Run: node formal/untrusted-task-budget-model.mjs
// The model is NOT a refinement proof of ActorRuntime, a Graal sandbox test,
// or a compiler/backend execution receipt. Units are abstract, finite.
// Every reachable state in the finite domain is explored by BFS; there is
// no depth cutoff. Two carriers, two units of fuel and CPU, four time ticks.
// Mutation controls must produce a counterexample, not simply execute.
// A real runtime adapter must establish correspondence with logical task
// admission, per-carrier CPU segment accounting, suspension and retirement.
function verify() {
  const limit=2, deadline=3, horizon=4;
  const initial={phase:"ready",carrier:-1,now:0,deadline,fuel:limit,cpu:limit,usedFuel:0,usedCpu:0};
  const terminal=s=>s.phase==="failed"||s.phase==="done";
  const end=(s,phase)=>({...s,phase,carrier:-1});
  const actions=["dispatch0","dispatch1","fuel","cpu","yield","tick","cancel","finish"];
  function step(s,a,mutant) {
    if(a==="tick") {
      if(s.now===horizon)return null;
      const next={...s,now:s.now+1};
      return !terminal(s)&&next.now>=s.deadline?end(next,"failed"):next;
    }
    if(terminal(s)){
      if(mutant==="terminal-resume"&&a==="dispatch0")return {...s,phase:"running",carrier:0};
      return null;
    }
    if(a==="cancel")return end(s,"failed");
    if(a==="dispatch0"||a==="dispatch1"){
      if(s.phase!=="ready"&&s.phase!=="suspended")return null;
      let next={...s};
      if(s.phase==="suspended"){
        if(mutant==="fuel-reset")next.fuel=limit;
        if(mutant==="cpu-reset")next.cpu=limit;
        if(mutant==="deadline-reset")next.deadline=next.now+deadline;
      }
      if(next.now>=next.deadline||next.fuel===0||next.cpu===0)return end(next,"failed");
      return {...next,phase:"running",carrier:Number(a.slice(-1))};
    }
    if(s.phase!=="running")return null;
    if(a==="yield")return end(s,"suspended");
    if(a==="finish")return end(s,"done");
    if(a==="fuel"||a==="cpu"){
      const used=a==="fuel"?"usedFuel":"usedCpu";
      if(s.now>=s.deadline||s[a]===0){
        if(mutant==="overrun"&&s[a]===0)return {...s,[used]:s[used]+1};
        return end(s,"failed");
      }
      return {...s,[a]:s[a]-1,[used]:s[used]+1};
    }
    return null;
  }
  function violation(prev,next){
    if(next.fuel<0||next.cpu<0||next.usedFuel+next.fuel!==limit||next.usedCpu+next.cpu!==limit)return "logical budget conservation";
    if(next.deadline!==deadline)return "absolute deadline conservation";
    if(next.usedFuel>limit||next.usedCpu>limit)return "budget overrun";
    if(next.usedFuel<prev.usedFuel||next.usedCpu<prev.usedCpu)return "monotonic accounting";
    if(terminal(prev)&&next.phase!==prev.phase)return "terminal state resurrection";
    if(next.phase==="running"&&(next.carrier<0||next.carrier>1))return "missing physical carrier";
    if(next.phase!=="running"&&next.carrier!==-1)return "carrier retained outside running";
    if(!terminal(next)&&next.now>=deadline)return "live past absolute deadline";
    return null;
  }
  function explore(mutant){
    const seen=new Set([JSON.stringify(initial)]), queue=[{state:initial,trace:[]}];
    let edges=0;
    for(let i=0;i<queue.length;i++){
      const {state,trace}=queue[i];
      for(const a of actions){
        const next=step(state,a,mutant);
        if(!next)continue;
        edges++;
        const witness=[...trace,a], bad=violation(state,next);
        if(bad)return {states:seen.size,edges,violation:bad,witness};
        const key=JSON.stringify(next);
        if(!seen.has(key)){seen.add(key);queue.push({state:next,trace:witness});}
      }
    }
    return {states:seen.size,edges,violation:null};
  }
  const reference=explore("none");
  if(reference.violation)throw Error(JSON.stringify(reference));
  const mutants={};
  for(const name of ["fuel-reset","cpu-reset","deadline-reset","terminal-resume","overrun"]){
    const result=explore(name);
    if(!result.violation)throw Error("undetected mutant: "+name);
    mutants[name]=result;
  }
  return {reference,mutants};
}
console.log(JSON.stringify(verify(),null,2));
