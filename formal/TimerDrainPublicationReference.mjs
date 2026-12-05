// Bounded reference for #2283. Timer stages: active, terminal, cleanup, drained.
// Observer states: pending, timeout, producer completed, cancelled.
// One independent shared producer; timer/observer cancel and cleanup simplified.
// This is not a Java implementation, JMM, liveness or native execution proof.
function explore(n, mode) {
  const start = {timers:Array(n).fill(0),obs:Array(n).fill(0),producer:0};
  const key = s => JSON.stringify(s), q = [start], seen = new Set([key(start)]);
  let edges=0, violations=0, terminals=0;
  for(let i=0;i<q.length;i++){
    const s=q[i];
    if(s.obs.some((o,j)=>o===1&&s.timers[j]!==3)) violations++;
    if(s.obs.every(o=>o!==0)) terminals++;
    const add=f=>{const t={timers:s.timers.slice(),obs:s.obs.slice(),producer:s.producer};f(t);edges++;const k=key(t);if(!seen.has(k)){seen.add(k);q.push(t)}};
    if(!s.producer)add(t=>t.producer=1);
    for(let j=0;j<n;j++){
      if(s.timers[j]===0)add(t=>t.timers[j]=1);
      if(s.timers[j]===1)add(t=>t.timers[j]=2);
      if(s.timers[j]===2)add(t=>t.timers[j]=3);
      if(s.obs[j]===0){
        if(s.timers[j]>=(mode==="terminal-only"?1:mode==="before-drain"?2:3))add(t=>t.obs[j]=1);
        if(s.producer)add(t=>t.obs[j]=2);
        add(t=>t.obs[j]=3);
      }
    }
  }
  return {n,mode,states:q.length,edges,violations,terminals};
}
function verify(){
  const good=[1,2,3,4].map(n=>explore(n,"drained"));
  const bad=["terminal-only","before-drain"].map(m=>explore(3,m));
  const states=good.reduce((s,r)=>s+r.states,0), edges=good.reduce((s,r)=>s+r.edges,0);
  if(states!==38320||edges!==210134||good.some(r=>r.violations!==0||r.terminals===0)||bad[0].violations!==1780||bad[1].violations!==818) throw Error("timer drain reference mismatch");
  return {good,bad,states,edges};
}
console.log(JSON.stringify(verify()));
console.log("TIMER_DRAIN_REFERENCE_PASS states=38320 transitions=210134 violations=0 mutants=2");
