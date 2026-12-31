// Abstract two-thread lock-order witness; no production runtime execution.
function verify(){
  const check=(b,m)=>{if(!b)throw Error(m)};
  // R = runtime lifecycle, A = same actor lifecycle, L = ledger, B = budget.
  // The publication step represents a synchronous output completion callback.
  const host=[["take","R"],["take","A"],["take","L"],["take","B"],["drop","B"],["drop","L"],["drop","A"],["drop","R"]];
  const current=[["take","A"],["take","R"],["drop","R"],["drop","A"]];
  const deferred=[["take","A"],["drop","A"],["take","R"],["drop","R"],["take","A"],["take","L"],["take","B"],["drop","B"],["drop","L"],["drop","A"]];
  const key=s=>JSON.stringify([s.pc,s.held]);
  function explore(paths){
    const init={pc:[0,0],held:{R:-1,A:-1,L:-1,B:-1}},q=[{s:init,trace:[]}],seen=new Set([key(init)]);
    let transitions=0,terminal=0,deadlocks=0,witness=null;
    for(let j=0;j<q.length;j++){
      const {s,trace}=q[j];let enabled=0;
      for(let t=0;t<2;t++){
        if(s.pc[t]===paths[t].length)continue;
        const [op,k]=paths[t][s.pc[t]];
        if(op==="take"&&s.held[k]!==-1)continue;
        if(op==="drop")check(s.held[k]===t,"invalid release");
        const n={pc:s.pc.slice(),held:{...s.held}};n.pc[t]++;n.held[k]=op==="take"?t:-1;
        enabled++;transitions++;
        const k2=key(n);if(!seen.has(k2)){seen.add(k2);q.push({s:n,trace:[...trace,t+":"+op+" "+k]});}
      }
      if(enabled===0){
        if(s.pc.every((p,t)=>p===paths[t].length)){terminal++;check(Object.values(s.held).every(x=>x===-1),"terminal leak");}
        else{deadlocks++;if(witness===null)witness=trace;}
      }
    }
    return {states:q.length,transitions,terminal,deadlocks,witness};
  }
  const observed=explore([host,current]),target=explore([host,deferred]);
  check(observed.deadlocks>0&&target.deadlocks===0&&target.terminal>0,"nonvacuous ordering comparison");
  return {observed,target};
}
console.log(JSON.stringify(verify()));
