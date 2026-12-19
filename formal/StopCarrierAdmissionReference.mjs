// Bounded, single-step scheduling admission model; complements CarrierStopReturnSpectrum.
// No claim about actual RootTask placement, eventual fairness, deadlines, or runtime refinement.
// Non-root occupied lanes are held fixed for one observation; independent cleanup lane is assumed runnable.
function verifyStopCarrierAdmission() {
  const report={cases:0,blocked:0,rootParkingDeadlocks:0,mutants:{ignoreBusy:0,ignoreAffinity:0,releaseParkedRoot:0,retainSuspendedRoot:0,ignoreIndependentLane:0}};
  // Ordinary occupied lanes do not release within this one scheduling step.
  // Root occupies its own lane until it either parks or suspends; an independent cleanup lane, if present, is eligible.
  function enabled(lanes,root,busy,eligible,suspend,independent,mutant=""){
    if(independent&&mutant!=="ignoreIndependentLane")return true;
    for(let lane=0;lane<lanes;lane++){
      if(!(eligible&(1<<lane))&&mutant!=="ignoreAffinity")continue;
      if(lane===root){
        if((suspend&&mutant!=="retainSuspendedRoot")||mutant==="releaseParkedRoot")return true;
      }else if(!(busy&(1<<lane))||mutant==="ignoreBusy")return true;
    }
    return false;
  }
  for(let n=1;n<=4;n++)for(let root=0;root<n;root++)for(let busy=0;busy<(1<<n);busy++) {
    const rootBit=1<<root,mask=(1<<n)-1;
    if(busy&rootBit)continue;
    for(let eligible=0;eligible<=mask;eligible++)for(const independent of [false,true])for(const suspend of [false,true]){
      const unavailable=busy|(suspend?0:rootBit);
      const expected=independent||Boolean(eligible&mask&~unavailable);
      if(enabled(n,root,busy,eligible,suspend,independent)!==expected)throw Error("admission mismatch");
      const parked=enabled(n,root,busy,eligible,false,independent);
      const yielded=enabled(n,root,busy,eligible,true,independent);
      if(parked&&!yielded)throw Error("yield removed progress");
      if(!suspend&&!parked&&yielded)report.rootParkingDeadlocks++;
      if(!expected)report.blocked++;
      report.cases++;
      for(const m of Object.keys(report.mutants))if(enabled(n,root,busy,eligible,suspend,independent,m)!==expected)report.mutants[m]++;
    }
  }
  if(!report.rootParkingDeadlocks||Object.values(report.mutants).some(x=>x===0))throw Error("vacuous controls");
  return report;
}
console.log(JSON.stringify(verifyStopCarrierAdmission()));
