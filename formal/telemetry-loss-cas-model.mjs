// Finite sequentially consistent CAS model; not a JVM memory-model proof.
import assert from 'node:assert/strict';
const MAX=3, LIMIT=MAX+1;
function explore(initial,mutant=false){
 let visits=0,edges=0,checks=0,failures=0;const seen=new Set();
 function step(state,done,read){
  const key=JSON.stringify([state,done,read]);if(seen.has(key))return;seen.add(key);visits++;
  const count=done.reduce((a,b)=>a+b,0);
  checks++;if(state!==Math.min(initial+count,LIMIT))failures++;
  for(let i=0;i<3;i++){
   if(done[i]===2)continue;
   const d=done.slice(),r=read.slice();
   let next=state;
   if(r[i]===-1){r[i]=state;}
   else if(r[i]===LIMIT){d[i]++;r[i]=-1;}
   else if(r[i]===state||mutant){next=r[i]+1;d[i]++;r[i]=-1;}
   else{r[i]=state;}
   edges++;step(next,d,r);
  }
 }
 step(initial,[0,0,0],[-1,-1,-1]);return {visits,edges,checks,failures};
}
let total={visits:0,edges:0,checks:0,failures:0},bad=0;
for(let n=0;n<=MAX;n++){
 const x=explore(n);for(const k in total)total[k]+=x[k];
 bad+=explore(n,true).failures;
}
assert.deepEqual(total,{visits:1472,edges:3540,checks:1472,failures:0});
assert.equal(bad,862);
console.log(JSON.stringify({total,stale_CAS_mutant_failures:bad}));
