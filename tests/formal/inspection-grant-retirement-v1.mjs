// Abstract two-generation grant/CONTROL retirement protocol, Java #2906.
// Does not model Java CAS microsteps, JMM, scheduling fairness, timer expiry or runtime refinement.
function verify(){
  // Two bounded request generations sharing one grant. Atomic abstract transitions,
  // not a Java memory-model refinement. Slot capacity 2, one owner at a time.
  const start={owner:0,phase:["new","new"],published:["none","none"],slot:[false,false],retired:[false,false]};
  const clone=s=>JSON.parse(JSON.stringify(s));
  function transitions(s,mutant){
    const out=[];
    function add(name,edit){const t=clone(s);edit(t);out.push([name,t]);}
    for(let i=0;i<2;i++){
      const p=s.phase[i],id=i+1;
      function release(t){if(!t.retired[i]||mutant==="stale-release"){t.owner=0;t.retired[i]=true;}}
      if(p==="new"&&s.owner===0&&(i===0||s.published[0]!=="none"))add("admit"+id,t=>{t.owner=id;t.slot[i]=true;t.phase[i]="queued";});
      if(p==="queued"){
        add("start"+id,t=>{t.phase[i]="running";});
        add("queued-timeout"+id,t=>{t.phase[i]="revoked";if(mutant!=="publish-first")release(t);t.published[i]="timeout";if(mutant==="early-slot")t.slot[i]=false;});
        add("dispatch-reject"+id,t=>{release(t);t.slot[i]=false;t.phase[i]="done";t.published[i]="reject";});
      }
      if(p==="revoked")add("old-drain"+id,t=>{release(t);t.slot[i]=false;t.phase[i]="done";});
      if(p==="running"){
        if(s.published[i]==="none")add("running-timeout"+id,t=>{if(mutant==="running-release")release(t);t.published[i]="timeout";});
        add("finish"+id,t=>{release(t);t.slot[i]=false;t.phase[i]="done";if(t.published[i]==="none")t.published[i]="success";});
      }
    }
    return out;
  }
  function violation(s){
    for(let i=0;i<2;i++){
      const p=s.phase[i],id=i+1;
      if((p==="queued"||p==="running")&&(s.owner!==id||s.retired[i]))return "live request lost its grant";
      if(p==="revoked"&&(s.owner===id||!s.retired[i]||s.published[i]!=="timeout"))return "queued timeout visible before release";
      if(s.slot[i]!==["queued","running","revoked"].includes(p))return "physical slot accounting";
      if(p==="done"&&(!s.retired[i]||s.owner===id||s.published[i]==="none"))return "retirement before publication";
    }
    if(s.owner!==0&&!["queued","running"].includes(s.phase[s.owner-1]))return "orphan grant";
    return null;
  }
  function explore(mutant=""){
    const q=[[start,[]]],seen=new Set([JSON.stringify(start)]);let edges=0,overlap=false,runningTimeout=false;
    for(let k=0;k<q.length;k++){
      const [s,trace]=q[k];
      const bad=violation(s);if(bad)return {bad,trace,states:seen.size,edges};
      overlap ||= s.phase[0]==="revoked"&&s.owner===2&&s.slot[0]&&s.slot[1];
      runningTimeout ||= s.phase.some((p,i)=>p==="running"&&s.published[i]==="timeout");
      for(const [action,t] of transitions(s,mutant)){edges++;const key=JSON.stringify(t);if(!seen.has(key)){seen.add(key);q.push([t,[...trace,action]]);}}
    }
    return {states:seen.size,edges,overlap,runningTimeout};
  }
  const baseline=explore();
  if(baseline.bad||!baseline.overlap||!baseline.runningTimeout)throw Error(JSON.stringify(baseline));
  const mutants=Object.fromEntries(["publish-first","early-slot","stale-release","running-release"].map(m=>[m,explore(m)]));
  if(Object.values(mutants).some(x=>!x.bad))throw Error(JSON.stringify(mutants));
  return {baseline,mutants};
}
console.log(JSON.stringify(verify()));
