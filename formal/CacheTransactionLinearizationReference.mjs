// Two workers, two calls each, two isolated abstract cache profiles, empty and two nonempty snapshots.
// Model assumes exclusive lock from snapshot read through commit, no exceptions other than modeled rejection.
// Independent oracle enumerates serial orders consistent with observed real-time and worker order.
// Bounded reference only: not Java monitor/JMM, actual compiler refinement, liveness or unbounded proof.
function verifyCacheTransactions(){
  const ops=[["strict",1],["strict",2],["legacy",1],["legacy",2],["strict",-1],["legacy",-1],["strict",0],["legacy",0]];
  const initial=[0,0];
  const same=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  function spec(state,op){
    const p=op[0]==="strict"?0:1;
    if(op[1]<0)return {state:state.slice(),reply:"reject"};
    const next=state.slice();next[p]=op[1];
    return {state:next,reply:op[1]===0?"clear":state[p]===op[1]?"reuse":"rebuild"};
  }
  function check(history,final,program){
    const used=new Set();
    function dfs(state){
      if(used.size===4)return same(state,final);
      for(let i=0;i<4;i++){
        if(used.has(i))continue;
        if(i%2===1&&!used.has(i-1))continue;
        if(history.some((h,j)=>j!==i&&!used.has(j)&&h.end<history[i].start))continue;
        const out=spec(state,program[i]);
        if(out.reply!==history[i].reply)continue;
        used.add(i);if(dfs(out.state))return true;used.delete(i);
      }
      return false;
    }
    return dfs(initial);
  }
  function simulate(program,order,fault){
    const state=initial.slice(),history=Array.from({length:4},()=>({start:-1,end:-1,reply:null}));
    let owner=-1,t=0;const phase=[0,0],pos=[0,2],snapshot=[0,0];
    for(const actor of order){
      const i=pos[actor],op=program[i],p=op[0]==="strict"?0:1,slot=fault==="sharedProfile"?0:p;
      if(phase[actor]===0){history[i].start=t;phase[actor]=1;}
      else if(phase[actor]===1){if(fault!=="unlocked"&&owner!==-1)return null;owner=actor;snapshot[actor]=state[slot];phase[actor]=2;}
      else{
        if(fault!=="unlocked"&&owner!==actor)return null;
        const value=op[1];history[i].reply=value<0?"reject":value===0?"clear":snapshot[actor]===value?"reuse":"rebuild";
        if(value>=0)state[slot]=value;else if(fault==="publishRejected")state[slot]=2;
        if(value===0&&fault==="clearBoth")state[1-slot]=0;
        history[i].end=t;owner=-1;phase[actor]=0;pos[actor]++;
      }t++;
    }
    return {history,state};
  }
  const orders=[];
  function gen(a,b,seq){if(a===6&&b===6){orders.push(seq);return;}if(a<6)gen(a+1,b,[...seq,0]);if(b<6)gen(a,b+1,[...seq,1]);}
  gen(0,0,[]);
  const counts={programs:0,schedules:orders.length,admitted:0,linearizable:0,mutants:{sharedProfile:0,publishRejected:0,clearBoth:0,unlocked:0}};
  for(const a of ops)for(const b of ops)for(const c of ops)for(const d of ops){
    const program=[a,b,c,d];counts.programs++;
    for(const order of orders){
      const run=simulate(program,order,"none");
      if(run){counts.admitted++;if(!check(run.history,run.state,program))throw Error("nonlinearizable locked history");counts.linearizable++;}
      for(const fault of Object.keys(counts.mutants)){
        const bad=simulate(program,order,fault);
        if(bad&&!check(bad.history,bad.state,program))counts.mutants[fault]++;
      }
    }
  }
  if(Object.values(counts.mutants).some(n=>n===0))throw Error("surviving mutant");
  return counts;
}
console.log('CACHE_TRANSACTION_LINEARIZATION_PASS '+JSON.stringify(verifyCacheTransactions()));
