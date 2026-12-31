// Independent abstract threshold and mutation reference for LinkedScalarMir.
function verifyBudgetAlgebra() {
  // S(x)=min(x,B+1); nonnegative integer addition and max preserve S:
  // S(x+y)=S(S(x)+S(y)); S(max(x,y))=max(S(x),S(y)).
  // Therefore induction over a finite acyclic call graph preserves the
  // threshold decision of the unbounded structural cost recurrence.
  // This is a reference algebra, not a compiler refinement proof.
  let addition=0,branch=0,depth=0;
  const mutants={strictCutoff:0,omitBranch:0,sumArms:0,minArms:0,omitCallDepth:0};
  function check(ok,why){if(!ok)throw Error(why)}
  function additionCase(B,x,y){
    const exact=BigInt(x)+BigInt(y), S=n=>Math.min(n,B+1);
    const accepted=x<=B&&y<=B-x;
    check(accepted===(exact<=BigInt(B)),"checked add threshold");
    check(S(x+y)===S(S(x)+S(y)),"saturation addition");
    if((x<=B&&y<B-x)!==accepted)mutants.strictCutoff++;
    addition++;
  }
  function branchCase(B,p,a,b){
    const S=n=>Math.min(n,B+1);
    const exact=2n+BigInt(p)+BigInt(Math.max(a,b));
    const yes=BigInt(2+p)+BigInt(a),no=BigInt(2+p)+BigInt(b);
    check(exact===(yes>no?yes:no),"branch maximum recurrence");
    check(S(2+p+Math.max(a,b))===S(S(2+p)+Math.max(S(a),S(b))),"branch saturation");
    const accept=exact<=BigInt(B);
    for(const [name,cost] of [["omitBranch",1+p+Math.max(a,b)],["sumArms",2+p+a+b],["minArms",2+p+Math.min(a,b)]])if((cost<=B)!==accept)mutants[name]++;
    branch++;
  }
  for(let B=1;B<=24;B++){
    for(let x=0;x<=B+2;x++)for(let y=0;y<=B+2;y++)additionCase(B,x,y);
    for(let p=0;p<=B+2;p++)for(let a=0;a<=B+2;a++)for(let b=0;b<=B+2;b++)branchCase(B,p,a,b);
  }
  const B=65536;
  for(let x=0;x<=B+1;x++){
    for(const y of new Set([0,1,B-1,B,B+1,B-x-1,B-x,B-x+1].filter(n=>n>=0)))additionCase(B,x,y);
  }
  const edge=[0,1,2,3,B-3,B-2,B-1,B,B+1];
  for(const p of edge)for(const a of edge)for(const b of edge)branchCase(B,p,a,b);
  for(let p=1;p<=17;p++)for(let a=1;a<=17;a++)for(let b=1;b<=17;b++){
    const expected=Math.max(p,a,b)<=16;
    check(expected===(p<=16&&a<=16&&b<=16),"depth threshold");
    if((Math.max(p,1,a-1,b-1)<=16)!==expected)mutants.omitCallDepth++;
    depth++;
  }
  for(const [name,n] of Object.entries(mutants))check(n>0,"surviving mutant "+name);
  return {addition,branch,depth,mutants};
}
console.log(JSON.stringify(verifyBudgetAlgebra()));
