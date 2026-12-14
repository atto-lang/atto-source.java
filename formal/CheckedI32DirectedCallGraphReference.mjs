// Exhaustive four-vertex directed graphs, declaration orders and limits. Abstract model, not Java implementation refinement.
function graphCheck(){
  const n=4,edges=[];for(let i=0;i<n;i++)for(let j=0;j<n;j++)if(i!==j)edges.push([i,j]);
  function perms(xs){return xs.length?xs.flatMap((v,i)=>perms(xs.filter((_,j)=>i!==j)).map(p=>[v,...p])):[[]]}
  function oracle(g,cap){function visit(v,path){if(path.includes(v)||path.length>=cap)return false;return g[v].every(w=>visit(w,[...path,v]));}return g.every((_,i)=>visit(i,[]))}
  function admit(g,order,cap,mutation){const memo=new Map(),active=new Set();function visit(v){if(active.has(v))throw Error("cycle");if(memo.has(v)){let h=memo.get(v);if(!mutation&&active.size+h>cap)throw Error("depth");return h}if(active.size>=cap)throw Error("depth");active.add(v);let h=1;for(const w of g[v])h=Math.max(h,1+visit(w));active.delete(v);memo.set(v,h);return h}try{for(const v of order)visit(v);return true}catch{return false}}
  let cases=0,mutantMismatch=0,accepted=0,rejected=0;
  const orders=perms([0,1,2,3]);for(let mask=0;mask<2**edges.length;mask++){const g=Array.from({length:n},()=>[]);edges.forEach(([i,j],k)=>{if(mask&(1<<k))g[i].push(j)});for(let cap=1;cap<=n;cap++){const exp=oracle(g,cap);for(const order of orders){cases++;if(exp)accepted++;else rejected++;if(admit(g,order,cap,false)!==exp)throw Error("reference mismatch");if(admit(g,order,cap,true)!==exp)mutantMismatch++}}}if(!mutantMismatch||!accepted||!rejected)throw Error("vacuous reference");return {cases,accepted,rejected,mutantMismatch};
}
console.log(JSON.stringify(graphCheck()));
