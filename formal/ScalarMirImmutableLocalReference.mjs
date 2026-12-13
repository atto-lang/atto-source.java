// Independent finite reference: checked signed i64, two immutable locals, source evaluation versus SSA interpretation.
// Not a production compiler differential or unbounded proof. Distinguishes trap site/order and unused initializer effects.
function verifyImmutableLocals(){
  const min=-(1n<<63n),max=(1n<<63n)-1n,values=[min,min+1n,-1n,0n,1n,max-1n,max],ops=["+","-","*"];
  const raw=(op,a,b)=>op==="+"?a+b:op==="-"?a-b:a*b;
  const source=(a,b,c,p,q,dependent,result)=>{
    let x=raw(p,a,b);if(x<min||x>max)return "trap:x";
    let y=raw(q,dependent?x:b,c);if(y<min||y>max)return "trap:y";
    return "ok:"+String(result==="x"?x:result==="y"?y:0n);
  };
  const ssa=(a,b,c,p,q,dependent,result,mutation="")=>{
    const ins=[{id:"x",op:p,left:"a",right:"b"},{id:"y",op:q,left:dependent?"x":"b",right:"c"}];
    let program=ins;
    if(mutation==="lazyUnused")program=ins.filter(i=>i.id===result||(i.id==="x"&&dependent&&result==="y"));
    if(mutation==="reorderIndependent"&&!dependent)program=[ins[1],ins[0]];
    const env={a,b,c};
    for(const i of program){const exact=raw(i.op,env[i.left],env[i.right]),n=BigInt.asIntN(64,exact);if(mutation!=="wrapOverflow"&&exact!==n)return "trap:"+i.id;env[i.id]=n}
    return "ok:"+String(result==="const"?0n:env[result]);
  };
  let cases=0,accepted=0,traps={x:0,y:0},mutants={lazyUnused:0,reorderIndependent:0,wrapOverflow:0};
  for(const a of values)for(const b of values)for(const c of values)for(const p of ops)for(const q of ops)for(const dependent of [false,true])for(const result of ["x","y","const"]){
    const expected=source(a,b,c,p,q,dependent,result),actual=ssa(a,b,c,p,q,dependent,result);
    if(expected!==actual)throw Error("reference mismatch");
    cases++;if(expected.startsWith("ok:"))accepted++;else traps[expected.slice(5)]++;
    for(const m of Object.keys(mutants))if(ssa(a,b,c,p,q,dependent,result,m)!==expected)mutants[m]++;
  }
  for(const [name,n] of Object.entries(mutants))if(!n)throw Error("surviving mutant "+name);
  return {cases,accepted,traps,mutants};
}
console.log(JSON.stringify(verifyImmutableLocals()));
