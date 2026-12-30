// Bounded interleaving specification, not a runtime refinement proof.
// Two reservation attempts for actor 0, one for actor 1; unit global cap.
// A preflight is not a reservation; commit revalidates epoch and capacity.
// Retirement releases accounting, old-epoch close cannot charge a successor.
function run() {
  const owners=[0,0,1], caps=[1,1], global=1;
  function explore(mutant) {
    const start={epoch:0,life:0,used:[0,0],ops:owners.map(()=>({phase:0,epoch:-1,ok:false,held:false}))};
    const seen=new Set(), queue=[{s:start,trace:[]}]; let transitions=0, complete=0, staleCloses=0;
    const key=s=>JSON.stringify(s), copy=s=>JSON.parse(JSON.stringify(s));
    seen.add(key(start));
    function invariant(s) {
      const count=[0,0];
      s.ops.forEach((o,i)=>{const a=owners[i];if(o.held&&(a===1||s.life!==1&&o.epoch===s.epoch))count[a]++;});
      return s.used.every((n,a)=>n>=0&&n<=caps[a]&&n===count[a])&&s.used[0]+s.used[1]<=global&&(s.life!==1||s.used[0]===0);
    }
    for(let pos=0;pos<queue.length;pos++){
      const {s,trace}=queue[pos];const next=[];
      if(s.life===0){const t=copy(s);t.life=1;t.used[0]=0;next.push([t,"retire"]);}
      if(s.life===1){const t=copy(s);t.life=2;t.epoch=1;next.push([t,"restart"]);}
      for(let i=0;i<owners.length;i++){
        const a=owners[i],o=s.ops[i],t=copy(s),v=t.ops[i];
        const live=a===1||s.life!==1, epoch=a===1?0:s.epoch;
        const fits=s.used[a]<caps[a]&&s.used[0]+s.used[1]<global;
        if(o.phase===0){v.phase=1;v.epoch=epoch;v.ok=live&&fits;next.push([t,"begin:"+i]);}
        if(o.phase===1){
          const valid=live&&o.epoch===epoch;
          const admitted=o.ok&&(mutant==="staleCommit" ? true : valid)&&(mutant==="snapshotCapacity" ? true : fits);
          v.phase=2;v.held=admitted;if(admitted)t.used[a]++;
          if(admitted&&!valid)return {violation:"stale admission",trace:[...trace,"commit:"+i]};
          next.push([t,"commit:"+i]);
        }
        if(o.phase===2){v.phase=3;v.held=false;if(o.held){if(live&&o.epoch===epoch)t.used[a]--;else{staleCloses++;if(mutant==="staleClose")t.used[a]--;}}next.push([t,"close:"+i]);}
      }
      if(s.ops.every(o=>o.phase===3)&&s.life===2)complete++;
      for(const [t,label] of next){transitions++;const tr=[...trace,label];if(!invariant(t))return {violation:"accounting or capacity",trace:tr};const k=key(t);if(!seen.has(k)){seen.add(k);queue.push({s:t,trace:tr});}}
    }
    return {states:seen.size,transitions,complete,staleCloses};
  }
  const baseline=explore("none");if(baseline.violation||!baseline.complete||!baseline.staleCloses)throw Error(JSON.stringify(baseline));
  const controls={};for(const m of ["staleCommit","snapshotCapacity","staleClose"]){const r=explore(m);if(!r.violation)throw Error("undetected "+m);controls[m]=r;}
  return {baseline,controls};
}
console.log(JSON.stringify(run()));
