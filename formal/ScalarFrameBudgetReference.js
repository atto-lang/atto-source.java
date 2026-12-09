// Bounded reference for historical source receive byte-budget accounting, not runtime or frame-count/identity quota proof. Tail pops before admission. Failed call cancels owned execution; no rollback of old activation.
function verifyFrameBudget(){
 const sizes=Array.from({length:64},(_,i)=>16+9*(i+1)), root=64, stats={cases:0,accepted:0,rejected:0,mutants:{pushBeforePop:0,leakOnFailure:0,skipQuota:0,loseOtherOwner:0}};
 for(const old of sizes)for(const next of sizes)for(const prefix of [[],[25],[592,133]])for(const other of [0,64,197])for(const op of ["call","tail"]){
  const prior=root+prefix.reduce((a,b)=>a+b,0)+old, target=prior+(op==="tail"?next-old:next);
  for(const budget of new Set([prior,Math.max(prior,target-1),Math.max(prior,target),Math.max(prior,target+1)].map(n=>n+other))){
   const allowed=target+other<=budget;
   const expect=[allowed,allowed?target+other:other,!allowed];
   function machine(mut){
    let frames=[root,...prefix,old], outside=other;
    if(op==="tail"&&mut!=="pushBeforePop")frames.pop();
    const used=()=>frames.reduce((a,b)=>a+b,0)+outside;
    if(mut!=="skipQuota"&&next>budget-used()){
     if(mut!=="leakOnFailure")frames=[];
     if(mut==="loseOtherOwner")outside=0;
     return [false,used(),true];
    }
    frames.push(next);
    if(op==="tail"&&mut==="pushBeforePop")frames.splice(frames.length-2,1);
    return [true,used(),false];
   }
   const equal=(a,b)=>a.every((v,i)=>v===b[i]);
   if(!equal(machine("none"),expect))throw Error("budget accounting");
   stats.cases++;if(allowed)stats.accepted++;else stats.rejected++;
   for(const m of Object.keys(stats.mutants))if(!equal(machine(m),expect))stats.mutants[m]++;
  }
 }
 if(Object.values(stats.mutants).some(n=>n===0))throw Error("vacuous mutation");
 return stats;
}
const stats=verifyFrameBudget();
if(JSON.stringify(stats)!==JSON.stringify({"cases":239328,"accepted":129312,"rejected":110016,"mutants":{"pushBeforePop":55584,"leakOnFailure":110016,"skipQuota":110016,"loseOtherOwner":73344}}))throw Error('coverage drift');
console.log('SCALAR_FRAME_BUDGET_REFERENCE_PASS '+JSON.stringify(stats));
