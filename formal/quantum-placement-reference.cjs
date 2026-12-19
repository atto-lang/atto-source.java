function placementReference() {
  "use strict";
  // Finite reference only: three resolved callable identities, not a parser or runtime.
  const CPU=0,GPU=1,QPU=2;
  function admitted(labels, edges, mode=0) {
    for(let i=0;i<3;i++) for(let j=0;j<3;j++) {
      if((edges & (1<<(3*i+j))) && labels[i]===QPU &&
          labels[j]!==QPU && !(mode===1 && labels[j]===CPU) &&
          !(mode===2 && labels[j]===GPU)) return false;
    }
    return true;
  }
  function closure(labels, edges) {
    let reach=Array.from({length:3},(_,i)=>Array.from({length:3},(_,j)=>i===j || Boolean(edges&(1<<(3*i+j)))));
    for(let k=0;k<3;k++) for(let i=0;i<3;i++) for(let j=0;j<3;j++)
      reach[i][j] ||= reach[i][k] && reach[k][j];
    return !reach.some((row,i)=>labels[i]===QPU && row.some((v,j)=>v && labels[j]!==QPU));
  }
  let graphs=0, accepted=0,rejected=0; const witnesses=[null,null];
  for(let a=0;a<3;a++) for(let b=0;b<3;b++) for(let c=0;c<3;c++) {
    const labels=[a,b,c];
    for(let edges=0;edges<512;edges++) {
      graphs++; const good=admitted(labels,edges);
      if(good!==closure(labels,edges)) throw Error("call graph closure mismatch");
      good?accepted++:rejected++;
      for(let m=1;m<=2;m++) if(!witnesses[m-1] && admitted(labels,edges,m) && !closure(labels,edges))
        witnesses[m-1]={labels,edges};
    }
  }
  // Explicitly selected backend only; simulator is a distinct test backend.
  const targets=["cpu","gpu","qpu","conflict"], backends=["none","cpu","gpu","qpu","sim"];
  function dispatch(target, backend, ready, mode=0) {
    if(target==="conflict") return "reject";
    if(ready && target===backend) return backend;
    if(mode===1 && target==="qpu") return "cpu";
    if(mode===2 && target==="qpu" && backend==="sim" && ready) return "sim";
    if(mode===3 && !ready && target===backend) return backend;
    return "reject";
  }
  let dispatchCases=0, permitted=0; const dispatchWitnesses=[null,null,null];
  for(const target of targets) for(const backend of backends) for(const ready of [false,true]) {
    dispatchCases++;
    const expected=ready && ["cpu","gpu","qpu"].includes(target) && target===backend ? target:"reject";
    if(dispatch(target,backend,ready)!==expected) throw Error("dispatch mismatch");
    if(expected!=="reject") permitted++;
    for(let m=1;m<=3;m++) if(!dispatchWitnesses[m-1] && dispatch(target,backend,ready,m)!==expected)
      dispatchWitnesses[m-1]={target,backend,ready};
  }
  if(witnesses.some(x=>!x)||dispatchWitnesses.some(x=>!x)||!accepted||!rejected||permitted!==3) throw Error("vacuous model");
  return {graphs,accepted,rejected,dispatchCases,permitted,mutationControls:5,witnesses,dispatchWitnesses};
}
console.log(JSON.stringify(placementReference()));
