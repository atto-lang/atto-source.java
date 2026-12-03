// Finite specification model, not a proof of compiler refinement.
// 0 absent, 1 actor, 2 ordinary class, 3 alias/interface.
function verify() {
  const cells = [];
  for (let p=0;p<2;p++) for(let n=0;n<2;n++) for(let t=0;t<2;t++) cells.push({p,n,t});
  const mutants = {shortName:0, crossPackage:0, kindBlind:0, foreignOverrides:0};
  let checks=0;
  function oracle(k,q) {
    const local=cells.findIndex(c=>c.p===q.p&&c.n===q.n&&c.t===q.t);
    if(k[local]===1)return "bind";
    if(k[local]!==0)return "wrong-kind";
    if(cells.some((c,i)=>c.p===q.p&&c.n!==q.n&&c.t===q.t&&k[i]!==0))return "namespace";
    return "unknown";
  }
  function indexed(k,q,m) {
    const owners=new Map();
    for(let i=0;i<cells.length;i++)if(k[i]!==0){
      const c=cells[i], key=m==="crossPackage"?c.t:c.p+":"+c.t;
      if(!owners.has(key))owners.set(key,[]);
      owners.get(key).push({p:c.p,n:c.n,kind:k[i]});
    }
    const list=owners.get(m==="crossPackage"?q.t:q.p+":"+q.t)||[];
    const local=list.find(c=>c.n===q.n);
    if(m==="shortName"&&list.some(c=>c.kind===1))return "bind";
    if(m==="foreignOverrides"&&list.some(c=>c.n!==q.n))return "namespace";
    if(local)return local.kind===1||m==="kindBlind"?"bind":"wrong-kind";
    return list.length?"namespace":"unknown";
  }
  for(let mask=0;mask<4**cells.length;mask++){
    let x=mask;const k=cells.map(()=>{const v=x%4;x=Math.floor(x/4);return v;});
    for(const q of cells){
      const want=oracle(k,q);
      if(indexed(k,q,"")!==want)throw Error("oracle mismatch");
      checks++;
      for(const m of Object.keys(mutants))if(indexed(k,q,m)!==want)mutants[m]++;
    }
  }
  if(checks!==524288||Object.values(mutants).some(x=>x===0))throw Error("incomplete controls");
  return {checks,mutants};
}
console.log(JSON.stringify(verify()));
