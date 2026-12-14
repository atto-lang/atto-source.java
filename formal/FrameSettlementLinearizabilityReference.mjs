// Abstract atomic settlement vs independent real-time serial specification.
// Two root-only invocations; three complete/cancel calls; no nested frames, scheduler/JMM or concrete refinement claim.
function run(){
  // Three calls, each invoke (snapshot), atomic settlement, response.
  // R=running, S=suspended, T=retired. Each live root accounts 64 bytes.
  const states=['R','S','T'], layouts=[[0,0,0],[0,0,1]];
  const permutations=[[0,1,2],[0,2,1],[1,0,2],[1,2,0],[2,0,1],[2,1,0]];
  const schedules=[];
  function generate(prefix,counts){
    if(prefix.length===9){schedules.push(prefix);return;}
    for(let i=0;i<3;i++)if(counts[i]<3){const next=counts.slice();next[i]++;generate([...prefix,i],next);}
  }
  generate([], [0,0,0]);
  function spec(initial,calls,order){
    const phase=initial.slice(),results=Array(3);
    for(const i of order){
      const [target,op]=calls[i];
      if(op==='complete'&&phase[target]!=='S'){results[i]='rejected';continue;}
      phase[target]='T';results[i]='ok';
    }
    return {phase,results,bytes:64*phase.filter(x=>x!=='T').length};
  }
  function simulate(initial,calls,schedule,mode){
    const phase=initial.slice(),results=Array(3),snapshot=Array(3),stage=[0,0,0],inv=Array(3),ret=Array(3);
    let bytes=64*phase.filter(x=>x!=='T').length;
    for(let t=0;t<schedule.length;t++){
      const i=schedule[t], [target,op]=calls[i],step=stage[i]++;
      if(step===0){inv[i]=t;snapshot[i]=phase[target];}
      if(step===1){
        const observed=mode==='staleSettlement'?snapshot[i]:phase[target];
        if(op==='complete'&&observed!=='S'){results[i]=mode==='wrongRejection'?'ok':'rejected';continue;}
        results[i]='ok';
        if(observed!=='T')bytes-=64;
        phase[target]='T';
        if(mode==='foreignRetirement'&&op==='cancel'&&phase[1-target]!=='T'){phase[1-target]='T';bytes-=64;}
        if(mode==='duplicateRelease'&&op==='cancel'&&observed==='T')bytes-=64;
      }
      if(step===2)ret[i]=t;
    }
    return {phase,results,bytes,inv,ret};
  }
  function linearizable(actual,serial){
    return serial.some(({order,expected})=>{
      for(let i=0;i<3;i++)for(let j=i+1;j<3;j++)if(actual.ret[order[j]]<actual.inv[order[i]])return false;
      return actual.bytes===expected.bytes&&actual.phase.every((x,i)=>x===expected.phase[i])&&actual.results.every((x,i)=>x===expected.results[i]);
    });
  }
  const mutants=['staleSettlement','wrongRejection','foreignRetirement','duplicateRelease'];
  const rejectedMutants=Object.fromEntries(mutants.map(x=>[x,0]));
  let histories=0,overlapping=0,nonlinearizable=0;
  for(const a of states)for(const b of states)for(const targets of layouts)for(let mask=0;mask<8;mask++){
    const initial=[a,b],calls=targets.map((t,i)=>[t,(mask&(1<<i))?'cancel':'complete']);
    const serial=permutations.map(order=>({order,expected:spec(initial,calls,order)}));
    for(const schedule of schedules){
      const actual=simulate(initial,calls,schedule,'reference');
      histories++;
      if([0,1,2].some(i=>[0,1,2].some(j=>i<j&&actual.inv[i]<actual.ret[j]&&actual.inv[j]<actual.ret[i])))overlapping++;
      if(!linearizable(actual,serial))nonlinearizable++;
      for(const mutant of mutants)if(!linearizable(simulate(initial,calls,schedule,mutant),serial))rejectedMutants[mutant]++;
    }
  }
  if(histories!==241920||nonlinearizable!==0||Object.values(rejectedMutants).some(x=>x===0))throw Error('unexpected history results');
  return {schedules:schedules.length,histories,overlapping,nonlinearizable,rejectedMutants};
}
console.log('FRAME_SETTLEMENT_LINEARIZABILITY_PASS '+JSON.stringify(run()));
