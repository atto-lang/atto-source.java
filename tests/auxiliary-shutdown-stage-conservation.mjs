// Bounded independent reference, NOT implementation or Java memory-model proof.
// Stage outcomes: 0 success, 1..3 shared RuntimeException identities.
// Assumes all four stages return/throw RuntimeException, no preexisting suppressed entries,
// enabled suppression and no secondary failure while recording diagnostics.
// Source anchor OresContext.java blob cb52024d923e2c5bc6b3ed8001bfbfb86f3efcdd.
function verifyShutdownStages() {
  const names=["http","async","stdio","vm"];
  const stats={cases:0,quarantined:0,clean:0,aliasCases:0,mutations:{omitLast:0,replacePrimary:0,selfSuppress:0,reverseLabels:0}};
  const require=(b,msg)=>{if(!b)throw Error(msg);};
  for(let n=0;n<256;n++){
    const outcomes=Array.from({length:4},(_,i)=>(n>>(2*i))&3);
    let mask=0, primary=0, suppressed=[],attempts=[];
    for(let i=0;i<4;i++){
      attempts.push(i);
      const failure=outcomes[i];
      if(failure!==0){
        mask|=1<<i;
        if(primary===0)primary=failure;
        else if(primary!==failure)suppressed.push(failure);
      }
    }
    const failed=outcomes.map((id,i)=>({id,i})).filter(x=>x.id!==0);
    const expectedPrimary=failed[0]?.id??0;
    const expectedSuppressed=failed.slice(1).filter(x=>x.id!==expectedPrimary).map(x=>x.id);
    const labels=names.filter((_,i)=>(mask&(1<<i))!==0).join(",");
    const expectedLabels=failed.map(x=>names[x.i]).join(",");
    require(attempts.join(",")==="0,1,2,3","stage attempt conservation");
    require(primary===expectedPrimary,"first failure must remain primary");
    require(JSON.stringify(suppressed)===JSON.stringify(expectedSuppressed),"suppressed failure identity/order");
    require(labels===expectedLabels,"mask/label correspondence");
    require((mask!==0)===(primary!==0),"quarantine iff failed");
    stats.cases++;
    if(primary)stats.quarantined++;else stats.clean++;
    if(failed.slice(1).some(x=>x.id===expectedPrimary))stats.aliasCases++;
    if(failed.some(x=>x.i===3))stats.mutations.omitLast++;
    if(failed.some(x=>x.id!==expectedPrimary))stats.mutations.replacePrimary++;
    if(failed.slice(1).some(x=>x.id===expectedPrimary))stats.mutations.selfSuppress++;
    if(failed.length>1)stats.mutations.reverseLabels++;
  }
  require(stats.cases===256&&stats.clean===1&&stats.quarantined===255,"exhaustiveness");
  require(Object.values(stats.mutations).every(x=>x>0),"mutation witnesses");
  return stats;
}
console.log(JSON.stringify(verifyShutdownStages()));
