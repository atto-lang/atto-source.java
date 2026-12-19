// Bounded abstract reference, not Java implementation refinement.
function verify(){
  const fail=(s)=>{throw Error(s)};
  function expected(g,root){let seen=new Set([root]);for(let i=0;i<g.length;i++)for(let j=0;j<g.length;j++)if(seen.has(j))for(const x of g[j])if(x>=0)seen.add(x);return seen;}
  function copy(g,root,budget,cancel,mutant){
    const memo=new Map(),pending=[],draft=[];let tick=0;
    function step(){if(tick++===cancel)throw Error("refused");}
    function edge(i){step();if(i===-1)return -1;if(memo.has(i)&&mutant!=="duplicate")return memo.get(i);if(draft.length>=budget)throw Error("refused");const id=mutant==="sourceAlias"?i:g.length+draft.length;memo.set(i,id);draft.push({id,src:i,edges:[]});pending.push(draft[draft.length-1]);return id;}
    try{const r=edge(root);for(let k=0;k<pending.length;k++){const a=pending[k];a.edges=g[a.src].map(edge);if(mutant==="reverse")a.edges.reverse();}step();return {root:r,nodes:draft};}catch(e){if(e.message!=="refused")throw e;return mutant==="partial"&&draft.length?{root:draft[0].id,nodes:draft}:null;}
  }
  function check(g,root,budget,cancel,mutant){
    const before=JSON.stringify(g),seen=expected(g,root),r=copy(g,root,budget,cancel,mutant);
    const success=seen.size<=budget && (cancel<0||cancel>1+2*seen.size);
    if(JSON.stringify(g)!==before)fail("source mutation");
    if((r!==null)!==success)fail("admission/atomic publication");
    if(!r)return false;
    const ids=new Set(r.nodes.map(a=>a.id)),bySrc=new Map(r.nodes.map(a=>[a.src,a]));
    if(ids.size!==seen.size||bySrc.size!==seen.size||r.nodes.length!==seen.size)fail("bijection");
    for(const s of seen){const a=bySrc.get(s);if(!a||a.id<g.length)fail("source separation");
      for(let k=0;k<2;k++){const x=g[s][k];if(a.edges[k] !== (x===-1?-1:bySrc.get(x).id))fail("ordered edges/alias preservation");}}
    if(r.root!==bySrc.get(root).id)fail("root");return true;
  }
  let cases=0,accepted=0,mutants=new Set();
  for(let n=1;n<=3;n++)for(let code=0;code<(n+1)**(2*n);code++){
    let v=code;const g=Array.from({length:n},()=>Array.from({length:2},()=>{const a=v%(n+1)-1;v=Math.floor(v/(n+1));return a;}));
    for(let root=0;root<n;root++)for(let budget=0;budget<=n;budget++)for(let cancel=-1;cancel<=2*n+2;cancel++){
      if(check(g,root,budget,cancel,""))accepted++;cases++;
      for(const m of ["duplicate","sourceAlias","reverse","partial"])if(!mutants.has(m))try{check(g,root,budget,cancel,m);}catch(e){mutants.add(m);}
    }
  }
  if(mutants.size!==4)fail("mutation controls");
  return {cases,accepted,rejected:cases-accepted,mutants:[...mutants].sort()};
}
console.log(JSON.stringify(verify()));
