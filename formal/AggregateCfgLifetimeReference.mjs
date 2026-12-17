// Bounded abstract CFG reference; NOT Java compiler refinement or source provenance.
function verifyAggregateCfg() {
  // Reference for one always-created owner and one non-reusable loan.
  // Forward-only CFG; each vertex contains exactly one explicit event.
  const N=4, E=["NOP","CREATE","READ","BORROW","RELEASE","DROP","ESCAPE","SUSPEND"];
  const edges=[];for(let i=0;i<N;i++)for(let j=i+1;j<N;j++)edges.push([i,j]);
  const mutants=["skipExceptional","skipCleanup","allowSuspendedLoan","minimumJoin"];
  const killed=Object.fromEntries(mutants.map(m=>[m,0]));
  function forward(g,events,exceptional,mutation=""){
    const states=Array.from({length:g.length},()=>[]);states[0].push([0,0,0]);
    let storage=-1,exits=0;
    for(let v=0;v<g.length;v++){
      for(const [phase,loan,rank] of states[v]){
        let p=phase,l=loan,r=rank;
        switch(events[v]){
          case "CREATE":if(p!==0)return null;p=1;break;
          case "READ":if(p!==1)return null;break;
          case "BORROW":if(p!==1||l!==0)return null;l=1;break;
          case "RELEASE":if(p!==1||l!==1)return null;l=2;break;
          case "DROP":case "ESCAPE":if(p!==1||l===1)return null;p=2;if(events[v]==="ESCAPE")r=2;break;
          case "SUSPEND":if(p===1){if(l===1&&mutation!=="allowSuspendedLoan")return null;r=Math.max(r,1);}break;
        }
        if(g[v].length){for(const w of g[v])states[w].push([p,l,r]);}
        else {
          if(mutation==="skipExceptional"&&exceptional[v])continue;
          if(mutation!=="skipCleanup"&&(p!==2||l===1))return null;
          storage=storage<0?r:mutation==="minimumJoin"?Math.min(storage,r):Math.max(storage,r);exits++;
        }
      }
    }
    return exits?`${storage}:${exits}`:null;
  }
  // Independent path-position oracle, no forward transition implementation.
  function oracle(g,events){
    function paths(v){return g[v].length?g[v].flatMap(w=>paths(w).map(p=>[v,...p])):[[v]];}
    const ps=paths(0);let max=0;
    for(const path of ps){
      const t=path.map(v=>events[v]);
      const c=t.flatMap((e,i)=>e==="CREATE"?[i]:[]);
      const d=t.flatMap((e,i)=>e==="DROP"||e==="ESCAPE"?[i]:[]);
      const b=t.flatMap((e,i)=>e==="BORROW"?[i]:[]);
      const r=t.flatMap((e,i)=>e==="RELEASE"?[i]:[]);
      if(c.length!==1||d.length!==1||c[0]>=d[0]||b.length!==r.length||b.length>1)return null;
      if(b.length&&!(c[0]<b[0]&&b[0]<r[0]&&r[0]<d[0]))return null;
      for(let i=0;i<t.length;i++){
        if(t[i]==="READ"&&!(c[0]<i&&i<d[0]))return null;
        if(t[i]==="SUSPEND"&&b.length&&b[0]<i&&i<r[0])return null;
      }
      const crossed=t.some((e,i)=>e==="SUSPEND"&&c[0]<i&&i<d[0]);
      max=Math.max(max,t[d[0]]==="ESCAPE"?2:crossed?1:0);
    }
    return `${max}:${ps.length}`;
  }
  let graphs=0,cases=0,admitted=0,denied=0;
  for(let mask=0;mask<2**edges.length;mask++){
    const g=Array.from({length:N},()=>[]);
    edges.forEach(([u,v],i)=>{if(mask&(1<<i))g[u].push(v);});
    const reachable=new Set([0]);for(let v=0;v<N;v++)if(reachable.has(v))for(const w of g[v])reachable.add(w);
    if(reachable.size!==N)continue;graphs++;
    for(let code=0;code<E.length**N;code++){
      let n=code;const events=Array.from({length:N},()=>{const x=E[n%E.length];n=Math.floor(n/E.length);return x;});
      const want=oracle(g,events);
      for(let parity=0;parity<2;parity++){
        const exceptional=Array.from({length:N},(_,i)=>i%2===parity);
        const actual=forward(g,events,exceptional);
        if(actual!==want)throw Error(`refinement ${mask} ${code} ${parity} ${actual} ${want}`);
        cases++;if(actual===null)denied++;else admitted++;
        for(const m of mutants)if(forward(g,events,exceptional,m)!==want)killed[m]++;
      }
    }
  }
  const chain=Array.from({length:5},(_,i)=>i===4?[]:[i+1]);
  const loan=["CREATE","BORROW","SUSPEND","RELEASE","DROP"];
  if(oracle(chain,loan)!==null||forward(chain,loan,[], "allowSuspendedLoan")===null)throw Error("loan mutation control");
  killed.allowSuspendedLoan++;
  const diamond=[[1,2],[3],[3],[]], branch=["CREATE","SUSPEND","NOP","DROP"];
  if(forward(diamond,branch,[])!=="1:2"||forward(diamond,branch,[],"minimumJoin")!=="0:2")throw Error("join control");
  if(!admitted||!denied||Object.values(killed).some(x=>x===0))throw Error("vacuous reference");
  return {graphs,cases,admitted,denied,killed,directed:2};
}
console.log('AGGREGATE_CFG_REFERENCE_PASS '+JSON.stringify(verifyAggregateCfg()));
