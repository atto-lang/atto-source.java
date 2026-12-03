// Bounded portable reference for conservative reverse-import invalidation.
// Graph edge i->j means i imports j; all three units exist; all ABI/binding changes dirty their origin.
// No claim of source fingerprint completeness, graph extraction, Java refinement or concurrent cache publication.
function verifyReverseImportClosure(){
  const n=3,all=(1<<n)-1,bit=i=>1<<i;
  const has=(mask,i)=>(mask&bit(i))!==0;
  const edge=(graph,from,to)=>(graph&bit(from*n+to))!==0;
  function oracle(graph,dirty,abi){
    const reach=Array.from({length:n},(_,i)=>Array.from({length:n},(_,j)=>i===j||edge(graph,i,j)));
    for(let k=0;k<n;k++)for(let i=0;i<n;i++)for(let j=0;j<n;j++)reach[i][j]=reach[i][j]||(reach[i][k]&&reach[k][j]);
    let result=dirty;
    for(let i=0;i<n;i++)for(let j=0;j<n;j++)if(reach[i][j]&&has(abi,j))result|=bit(i);
    return result;
  }
  function closure(graph,dirty,abi,fault="none"){
    let seeds=fault==="propagateBody"?dirty:abi;
    let result=fault==="ignoreDirty"?seeds:dirty|seeds;
    if(fault==="rebuildAll")return all;
    const q=[];let seen=seeds;
    for(let i=0;i<n;i++)if(has(seeds,i))q.push(i);
    for(let index=0;index<q.length;index++){
      const changed=q[index];
      for(let dependent=0;dependent<n;dependent++){
        const connected=fault==="forwardEdges"?edge(graph,changed,dependent):edge(graph,dependent,changed);
        if(!connected)continue;
        result|=bit(dependent);
        if(fault!=="directOnly"&&!has(seen,dependent)){seen|=bit(dependent);q.push(dependent);}
      }
    }
    return result;
  }
  const faults=["propagateBody","ignoreDirty","rebuildAll","forwardEdges","directOnly"];
  const counts={graphs:1<<(n*n),cases:0,monotonicity:0,idempotence:0,bodyOnly:0,mutants:Object.fromEntries(faults.map(f=>[f,0]))};
  for(let graph=0;graph<counts.graphs;graph++)for(let dirty=0;dirty<=all;dirty++)for(let abi=0;abi<=all;abi++){
    if((abi&dirty)!==abi)continue; // ABI or binding changes are dirty at their origin
    const expected=oracle(graph,dirty,abi),actual=closure(graph,dirty,abi);
    if(actual!==expected)throw Error("reverse closure mismatch");
    counts.cases++;
    if(closure(graph,actual,abi)!==actual)throw Error("idempotence failed");
    counts.idempotence++;
    if(abi===0){if(actual!==dirty)throw Error("body-only fanout");counts.bodyOnly++;}
    for(let i=0;i<n;i++){
      const enlarged=closure(graph,dirty|bit(i),abi|bit(i));
      if((enlarged&actual)!==actual)throw Error("nonmonotonic ABI invalidation");
      counts.monotonicity++;
    }
    for(const fault of faults)if(closure(graph,dirty,abi,fault)!==expected)counts.mutants[fault]++;
  }
  if(Object.values(counts.mutants).some(n=>!n))throw Error("surviving fault");
  return counts;
}
console.log('REVERSE_IMPORT_CLOSURE_PASS '+JSON.stringify(verifyReverseImportClosure()));
