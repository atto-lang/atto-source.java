// Finite reference, not implementation refinement. Run with node.
function verify() {
  function permutations(a){if(!a.length)return [[]];return a.flatMap((v,i)=>permutations(a.filter((_,j)=>i!==j)).map(p=>[v,...p]));}
  function oracle(g,limit) {
    function paths(v,n){return n<=limit&&g[v].every(w=>paths(w,n+1));}
    return g.every((_,i)=>paths(i,1));
  }
  function admit(g,order,limit,fixed) {
    const memo=new Map(), active=new Set();
    function visit(v) {
      if(memo.has(v)){const h=memo.get(v);if(fixed&&active.size+h>limit)throw new Error("depth");return h;}
      if(active.has(v)||active.size>=limit)throw new Error("depth or cycle");
      active.add(v);
      let h=1;
      for(const w of g[v])h=Math.max(h,1+visit(w));
      active.delete(v);
      memo.set(v,h);return h;
    }
    try{for(const v of order)visit(v);return true;}catch(e){return false;}
  }
  const n=5, edges=[];for(let i=0;i<n;i++)for(let j=i+1;j<n;j++)edges.push([i,j]);
  let cases=0,mutantMismatch=0;
  const orders=permutations([0,1,2,3,4]);
  for(let mask=0;mask<2**edges.length;mask++){
    const g=Array.from({length:n},()=>[]);
    edges.forEach(([i,j],k)=>{if(mask&(1<<k))g[i].push(j);});
    for(let limit=1;limit<=n;limit++){
      const expected=oracle(g,limit);
      for(const order of orders){
        cases++;if(admit(g,order,limit,true)!==expected)throw new Error("fixed mismatch");
        if(admit(g,order,limit,false)!==expected)mutantMismatch++;
      }
    }
  }
  const chain=Array.from({length:33},(_,i)=>i===32?[]:[i+1]);
  const leafFirst=Array.from({length:33},(_,i)=>32-i);
  if(!admit(chain,leafFirst,32,false)||admit(chain,leafFirst,32,true)||oracle(chain,32))throw new Error("chain control");
  const cycle=[[1],[0]];
  if(admit(cycle,[0,1],32,true))throw new Error("cycle control");
  if(!mutantMismatch)throw new Error("mutation undetected");
  return {cases,mutantMismatch,chain33Rejected:true,cycleRejected:true};
}
console.log(JSON.stringify(verify()));
