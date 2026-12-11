// Independent bounded reference, not a proof of OresContext implementation, termination or JMM.
// All four close stages return or throw one of three shared RuntimeException identities.
// Suppression is enabled; no secondary exceptions arise while recording failures.
function verifyStageMutationRefinement() {
  const names = ["http","async","stdio","vm"];
  function execute(outcomes, mutant) {
    let primary=0, mask=0, suppressed=[], attempted=[];
    for(let i=0;i<4;i++) {
      if(mutant==="omitVM" && i===3) continue;
      attempted.push(i);
      const id=outcomes[i];
      if(id===0) continue;
      mask |= 1<<i;
      if(primary===0) primary=id;
      else if(mutant==="replacePrimary") primary=id;
      else if(primary!==id || mutant==="selfSuppress") suppressed.push(id);
    }
    let labels=names.filter((_,i)=>(mask&(1<<i))!==0);
    if(mutant==="reverseLabels") labels.reverse();
    return {attempted,primary,suppressed,labels,quarantine:primary!==0};
  }
  const counts={cases:0,clean:0,quarantined:0,mutationWitnesses:{omitVM:0,replacePrimary:0,selfSuppress:0,reverseLabels:0}};
  for(let n=0;n<256;n++){
    const outcomes=Array.from({length:4},(_,i)=>(n>>(2*i))&3);
    const failed=outcomes.map((id,i)=>({id,i})).filter(x=>x.id!==0);
    const primary=failed[0]?.id??0;
    const expected={attempted:[0,1,2,3],primary,suppressed:failed.slice(1).filter(x=>x.id!==primary).map(x=>x.id),labels:failed.map(x=>names[x.i]),quarantine:failed.length>0};
    const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
    if(!eq(execute(outcomes,""),expected)) throw Error("reference mismatch: "+n);
    counts.cases++;
    if(expected.quarantine) counts.quarantined++; else counts.clean++;
    for(const mutant of Object.keys(counts.mutationWitnesses)) if(!eq(execute(outcomes,mutant),expected)) counts.mutationWitnesses[mutant]++;
  }
  if(counts.cases!==256 || counts.clean!==1 || counts.quarantined!==255 || Object.values(counts.mutationWitnesses).some(x=>x===0)) throw Error("incomplete coverage");
  return counts;
}
console.log(JSON.stringify(verifyStageMutationRefinement()));
