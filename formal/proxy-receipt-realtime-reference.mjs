// Portable candidate receipt semantics, recovered from Java #2411 / #2312 / #44.
// Finite reference only: trusted verified receipts, no transport/authentication or runtime claim.
function main(){
  const initial=[0,0,0,0], rows=["10000101","11010011","11110011","11111000"], key=s=>s.join(","), same=(a,b)=>key(a)===key(b);
  const identity=[1,11,12,13,14,15,16,17,18], variants=[identity,...identity.map((_,i)=>identity.map((v,j)=>i===j?v+1:v)),null,identity.map((v,i)=>i===8?0:v)];
  const eqid=id=>id!==null&&id.length===identity.length&&id.every((v,i)=>v===identity[i]);
  function reference(s,e,id,mutant=""){
    let [stage,outcome,inbox,result]=s;
    if((!eqid(id)&&mutant!=="foreign")||(outcome!==0&&mutant!=="terminal")||e<0||e>=8)return [false,s];
    switch(e){
      case 0: stage=mutant==="regress"?1:Math.max(stage,1);break;
      case 1: if(stage<1)return [false,s];stage=Math.max(stage,2);break;
      case 2: if(stage<2&&mutant!=="earlyProcessed")return [false,s];stage=3;break;
      case 3: if(stage<1)return [false,s];inbox=1;break;
      case 4: if(stage!==3&&mutant!=="earlyDurable")return [false,s];result=1;break;
      case 5: if(stage!==0)return [false,s];outcome=1;break;
      case 6: if(stage===0||stage===3)return [false,s];outcome=2;break;
      case 7: if(stage===3)return [false,s];outcome=3;break;
    }
    if(mutant==="loseDurability"&&e===0)inbox=0;
    return [true,[stage,outcome,inbox,result]];
  }
  function table(s,e,id){
    const [stage,outcome,inbox,result]=s;
    if(!eqid(id)||outcome||e<0||e>=8||rows[stage][e]!=="1")return [false,s];
    return [true,[e<3?Math.max(stage,e+1):stage,e>=5?e-4:outcome,inbox||Number(e===3),result||Number(e===4)]];
  }
  function assert(ok,msg){if(!ok)throw Error(msg)}
  function invariant(s){const [stage,outcome,inbox,result]=s;return (!inbox||stage>=1)&&(!result||stage===3)&&(outcome!==1||stage===0)&&(outcome!==2||(stage===1||stage===2))&&(outcome!==3||stage!==3)}
  const reachable=new Map([[key(initial),initial]]), work=[initial];
  while(work.length){const s=work.pop();for(let e=0;e<8;e++){const [,n]=reference(s,e,identity);if(!reachable.has(key(n))){reachable.set(key(n),n);work.push(n)}}}
  const mutants=["foreign","terminal","regress","earlyProcessed","earlyDurable","loseDurability"], witnesses=Object.fromEntries(mutants.map(m=>[m,0]));
  let edges=0,rejected=0,accepted=0,identityDenied=0,inductive=0,closed=0;
  for(const s of reachable.values()){
    assert(invariant(s),"initial invariant");
    for(let e=0;e<9;e++)for(const id of variants){
      const a=reference(s,e,id),b=table(s,e,id);
      assert(a[0]===b[0]&&same(a[1],b[1]),"independent admission oracle");
      assert(invariant(a[1])&&reachable.has(key(a[1])),"closure");
      assert(a[1][0]>=s[0]&&a[1][2]>=s[2]&&a[1][3]>=s[3],"monotonicity");
      assert(!s[1]||(!a[0]&&same(s,a[1])),"terminal absorption");
      assert(a[0]||same(s,a[1]),"atomic rejection");
      if(!eqid(id)){assert(!a[0],"foreign identity");identityDenied++}
      for(const m of mutants){const v=reference(s,e,id,m);if(v[0]!==b[0]||!same(v[1],b[1]))witnesses[m]++}
      edges++;if(a[0])accepted++;else rejected++;
    }
  }
  // Independent induction over the entire declared finite state domain, not just BFS states.
  for(let s=0;s<4;s++)for(let o=0;o<4;o++)for(let i=0;i<2;i++)for(let r=0;r<2;r++){
    const state=[s,o,i,r];if(!invariant(state))continue;inductive++;
    for(let e=0;e<9;e++)for(const id of variants){assert(invariant(reference(state,e,id)[1]),"inductive violation");closed++}
  }
  const permutations=[[0,1,2],[0,2,1],[1,0,2],[1,2,0],[2,0,1],[2,1,0]];
  function history(s,ops,order){let state=s,returns=[false,false,false];for(const i of order){const op=ops[i],v=table(state,op%9,op<9?identity:null);returns[i]=v[0];state=v[1]}return returns.map(Number).join("")+":"+key(state)}
  let triples=0,serializations=0,ambiguous=0,impossible=0;
  for(const s of reachable.values())for(let a=0;a<18;a++)for(let b=0;b<18;b++)for(let c=0;c<18;c++){
    const hs=new Set(permutations.map(p=>history(s,[a,b,c],p)));triples++;serializations+=6;if(hs.size>1)ambiguous++;
    // Fabricate opposite boolean results but the same final state of the first history.
    const h=[...hs][0],fake=h.slice(0,3).replace(/[01]/g,x=>x==="0"?"1":"0")+h.slice(3);
    if(!hs.has(fake))impossible++;
  }
  assert(reachable.size===19&&accepted>0&&rejected>0&&ambiguous>0&&impossible>0&&Object.values(witnesses).every(n=>n>0),"nonvacuity");

  // Explicit intervals encode invocation and completion order, with no ties.
  // Histories are abstract receipts, not observations of concurrent execution.
  const intervals=[
    [[0,1],[2,3],[4,5]],
    [[0,3],[1,4],[5,6]],
    [[0,4],[1,5],[2,6]],
    [[0,2],[1,4],[3,5]],
    [[4,5],[0,3],[1,2]]
  ];
  const expectedOrders=["012","012,102","012,021,102,120,201,210","012,021,102","120,210"];
  let realTimeCases=0, admissibleSerializations=0, forbiddenSerializations=0, precedenceWitnesses=0, impossibleReceiptWitnesses=0;
  for(let k=0;k<intervals.length;k++){
    const spans=intervals[k];
    const orders=permutations.filter(p=>p.every((x,i)=>p.slice(i+1).every(y=>spans[y][1]>spans[x][0])));
    assert(orders.map(p=>p.join("")).join(",")===expectedOrders[k],"interval order oracle");
    for(const s of reachable.values())for(let a=0;a<18;a++)for(let b=0;b<18;b++)for(let c=0;c<18;c++){
      const ops=[a,b,c], legal=new Set(orders.map(p=>history(s,ops,p)));
      const illegal=permutations.filter(p=>!orders.includes(p));
      realTimeCases++;admissibleSerializations+=orders.length;forbiddenSerializations+=illegal.length;
      if(illegal.some(p=>!legal.has(history(s,ops,p))))precedenceWitnesses++;
      const sample=[...legal][0],fake=sample.slice(0,3).replace(/[01]/g,x=>x==="0"?"1":"0")+sample.slice(3);
      if(!legal.has(fake))impossibleReceiptWitnesses++;
    }
  }
  assert(precedenceWitnesses>0&&impossibleReceiptWitnesses>0,"nonvacuous precedence controls");
  return {realTimeCases,admissibleSerializations,forbiddenSerializations,precedenceWitnesses,impossibleReceiptWitnesses};

}
console.log('PROXY_REALTIME_REFERENCE_PASS '+JSON.stringify(main()));
