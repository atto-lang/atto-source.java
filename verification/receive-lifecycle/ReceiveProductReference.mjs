// Independent bounded receive lifecycle reference; not Java runtime refinement.
import assert from "node:assert/strict";
const R=0,S=1,T=2;
const names=["suspend","finish","complete","cancel"];
const table=[[S,T,null,T],[null,null,T,T],[null,null,null,T]];
function reference(phases, target, op) {
  const dest=table[phases[target]][op];
  if(dest===null)return {accepted:false,phases:[...phases]};
  const next=[...phases];next[target]=dest;
  return {accepted:true,phases:next};
}
function step(state,target,op,mutant="none"){
  const p=state.phases[target];
  let accepted=op===3||(op===0&&p===R)||(op===1&&p===R)||(op===2&&p===S);
  if(mutant==="duplicateComplete"&&op===2&&p===T)accepted=true;
  const next=[...state.phases];
  let bytes=state.bytes;
  if(accepted){
    const dest=op===0?S:T;
    if(p!==T&&dest===T)bytes--;
    if(mutant==="releaseOnSuspend"&&op===0)bytes--;
    if(mutant==="doubleRetire"&&p===T&&dest===T)bytes--;
    next[target]=dest;
    if(mutant==="foreignRetire"&&dest===T&&next.length>1){
      const other=(target+1)%next.length;
      if(next[other]!==T){next[other]=T;bytes--;}
    }
  }else if(mutant==="denialMutates")bytes--;
  return {accepted,phases:next,bytes};
}
function verify(state,target,op,mutant){
  const want=reference(state.phases,target,op),got=step(state,target,op,mutant);
  const expectedBytes=want.phases.filter(p=>p!==T).length;
  return got.accepted===want.accepted&&got.bytes===expectedBytes&&
    got.phases.every((p,i)=>p===want.phases[i]);
}
const mutants=["duplicateComplete","releaseOnSuspend","doubleRetire","foreignRetire","denialMutates"];
const killed=Object.fromEntries(mutants.map(m=>[m,0]));
let states=0,edges=0,denied=0;
for(let n=1;n<=6;n++){
  for(let code=0;code<3**n;code++){
    let x=code;const phases=Array.from({length:n},()=>{const p=x%3;x=Math.floor(x/3);return p;});
    const state={phases,bytes:phases.filter(p=>p!==T).length};states++;
    for(let t=0;t<n;t++)for(let op=0;op<names.length;op++){
      edges++;
      if(!reference(phases,t,op).accepted)denied++;
      assert.ok(verify(state,t,op,"none"),JSON.stringify({state,t,op}));
      for(const m of mutants)if(!verify(state,t,op,m))killed[m]++;
    }
  }
}
for(const m of mutants)assert.ok(killed[m]>0,m);
console.log(JSON.stringify({states,edges,denied,killed}));
