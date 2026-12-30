// Declaration-level invalidation reference. Inputs are already resolved, fixed,
// complete typed dependency facts; no source extraction or cache admission here.
// Edge mask 1 = interface/effect/ownership dependency, 2 = embedded body dependency.
// Change codes 0 unchanged, 1 body-only, 2 interface, 3 binding/lookup uncertainty.
function plan(edges, changes, fault = "") {
  const n = changes.length, recheck = Array(n).fill(false), codegen = Array(n).fill(false);
  const signals = Array(n).fill(0), queue = [];
  function mark(i, mask) {
    const fresh = mask & ~signals[i];
    if (fresh) { signals[i] |= fresh; queue.push([i, fresh]); }
  }
  for (let i=0;i<n;i++) {
    if (!changes[i] || (fault==="ignoreBinding" && changes[i]===3)) continue;
    recheck[i]=codegen[i]=true;
    mark(i, changes[i]===1 ? (fault==="bodyAsAbi"?3:2) : 3);
  }
  for (let pos=0;pos<queue.length;pos++) {
    const [provider, signal]=queue[pos];
    for (let consumer=0;consumer<n;consumer++) {
      let edge=edges[consumer*n+provider];
      if(fault==="ignoreBody") edge&=1;
      if ((edge&1) && (signal&1)) {
        recheck[consumer]=codegen[consumer]=true;
        if(fault!=="directOnly") mark(consumer,3);
      }
      if ((edge&2) && (signal&2)) {
        codegen[consumer]=true;
        if(fault!=="directOnly") mark(consumer,2);
      }
    }
  }
  return [recheck,codegen,signals];
}
// Independent synchronous fixed-point oracle: scan every edge from the previous
// round. Track interface and body reachability separately; no worklist.
function oracle(edges, changes) {
  const n=changes.length;
  let i=changes.map(c=>c>=2), b=changes.map(c=>c!==0), r=b.slice();
  for (;;) {
    const ni=i.slice(), nb=b.slice(), nr=r.slice();
    for(let x=0;x<n;x++) for(let y=0;y<n;y++) {
      const e=edges[x*n+y];
      if ((e&1) && i[y]) { ni[x]=true; nb[x]=true; nr[x]=true; }
      if ((e&2) && b[y]) nb[x]=true;
    }
    if(ni.every((v,k)=>v===i[k])&&nb.every((v,k)=>v===b[k])&&nr.every((v,k)=>v===r[k]))
      return [r,b,i.map((v,k)=>(v?1:0)|(b[k]?2:0))];
    i=ni;b=nb;r=nr;
  }
}
function verify() {
  const counts={graphs:0,cases:0,bodyOnly:0,unchanged:0,mutants:{ignoreBody:0,bodyAsAbi:0,directOnly:0,ignoreBinding:0}};
  const eq=(a,b)=>a.every((row,k)=>row.every((v,j)=>v===b[k][j]));
  // Three distinct declarations; every directed nonself edge is absent, ABI,
  // body or both. Self dependencies do not add new facts after a node is dirty;
  // the exhaustive domain excludes self edges, explicit control below includes one.
  const n=3, slots=[1,2,3,5,6,7];
  for(let graph=0;graph<4096;graph++) {
    const e=Array(9).fill(0);let g=graph;
    for(const slot of slots){e[slot]=g&3;g>>=2;}
    counts.graphs++;
    for(let edit=0;edit<64;edit++){
      const c=[edit&3,(edit>>2)&3,(edit>>4)&3], expected=oracle(e,c), actual=plan(e,c);
      if(!eq(actual,expected))throw Error("oracle mismatch "+graph+"/"+edit);
      if(actual[0].some((v,k)=>v&&!actual[1][k]))throw Error("recheck without codegen");
      counts.cases++;
      if(c.every(v=>v===0)){counts.unchanged++;if(actual[1].some(Boolean))throw Error("no-op rebuilt");}
      else if(c.every(v=>v<=1)){
        counts.bodyOnly++;
        if(actual[0].some((v,k)=>v!==(c[k]===1)))throw Error("body-only caused extra semantic recheck");
      }
      for(const fault of Object.keys(counts.mutants))if(!eq(plan(e,c,fault),expected))counts.mutants[fault]++;
    }
  }
  const self=[3,0,0,0,0,0,0,0,0];
  if(!eq(plan(self,[1,0,0]),oracle(self,[1,0,0])))throw Error("self edge");
  if(Object.values(counts.mutants).some(n=>!n))throw Error("undetected mutant");
  return counts;
}
console.log("DECLARATION_INVALIDATION_PASS "+JSON.stringify(verify()));
