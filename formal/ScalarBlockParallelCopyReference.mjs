// Finite independent model; not production compiler implementation or physical stack proof.
function checkEdges(){
 let cases=0,mutants={forward:0,backward:0,swapOnly:0,staleScratch:0};
 for(let n=1;n<=5;n++){
  const initial=Array.from({length:n},(_,i)=>i+11);
  for(let k=0;k<=n;k++){
   const choices=n**k;
   for(let code=0;code<choices;code++){
    let x=code;const src=[];for(let i=0;i<k;i++){src.push(x%n);x=Math.floor(x/n);}
    const expected=initial.slice();for(let i=0;i<k;i++)expected[i]=initial[src[i]];
    const staged=initial.slice(),scratch=src.map(s=>staged[s]);
    for(let i=0;i<k;i++)staged[i]=scratch[i];
    const same=(a,b)=>a.every((v,i)=>v===b[i]);
    if(!same(expected,staged))throw Error("parallel copy mismatch");
    const forward=initial.slice(),backward=initial.slice(),swapOnly=initial.slice(),stale=initial.slice();
    for(let i=0;i<k;i++)forward[i]=forward[src[i]];
    for(let i=k-1;i>=0;i--)backward[i]=backward[src[i]];
    for(let i=0;i<k;i++){const tmp=swapOnly[i];swapOnly[i]=swapOnly[src[i]];swapOnly[src[i]]=tmp;}
    for(let i=0;i<k;i++)stale[i]=i===k-1?0:scratch[i];
    if(!same(forward,expected))mutants.forward++;
    if(!same(backward,expected))mutants.backward++;
    if(!same(swapOnly,expected))mutants.swapOnly++;
    if(!same(stale,expected))mutants.staleScratch++;
    cases++;
   }
  }
 }
 if(Object.values(mutants).some(n=>n===0))throw Error("surviving mutant");
 return {cases,mutants};
}
console.log(JSON.stringify(checkEdges()));
