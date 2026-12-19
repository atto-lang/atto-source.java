// Bounded abstract reference for a single actor contract slot. No proof of Java implementation, body, package authentication, or executable safety.
function verifyActorContractWitness() {
  // Abstract single-slot model. A signature is (parameter type, return type,
  // mutable, ownership); 0=int, 1=bool, 2=void, 3=other.
  // All 12 provenance/shape gates must hold. No execution authority is granted.
  const gates=["actorKind","localNamespace","exactActor","exactActorUnit","publicMethod","visibleContract","uniqueSlot","trustedImports","rootModule","nonGeneric","noEffects","nonReserved"];
  const sigs=[];
  for(let p=0;p<4;p++)for(let r=0;r<4;r++)for(let m=0;m<2;m++)for(let o=0;o<2;o++)sigs.push({p,r,m,o});
  const full=(1<<gates.length)-1;
  const scalar=s=>s.p<2&&s.r<3&&s.o===0;
  const mutations=[...gates,"parameterType","returnType","mutability","scalarParameter","scalarReturn","ownership","runtimeAuthority"];
  const kills=Object.fromEntries(mutations.map(k=>[k,0]));
  let checks=0,accepted=0;
  const spec=(mask,a,b)=>({accepted:mask===full&&scalar(a)&&scalar(b)&&a.p===b.p&&a.r===b.r&&a.m===b.m,runtime:false});
  function candidate(mask,a,b,mutant) {
    const deny={accepted:false,runtime:false};
    for(let i=0;i<gates.length;i++)if(mutant!==gates[i]&&!(mask&(1<<i)))return deny;
    for(const s of [a,b]){
      if(mutant!=="scalarParameter"&&![0,1].includes(s.p))return deny;
      if(mutant!=="scalarReturn"&&![0,1,2].includes(s.r))return deny;
      if(mutant!=="ownership"&&s.o!==0)return deny;
    }
    if(mutant!=="parameterType"&&a.p!==b.p)return deny;
    if(mutant!=="returnType"&&a.r!==b.r)return deny;
    if(mutant!=="mutability"&&a.m!==b.m)return deny;
    return {accepted:true,runtime:mutant==="runtimeAuthority"};
  }
  const eq=(x,y)=>x.accepted===y.accepted&&x.runtime===y.runtime;
  function check(mask,a,b){
    const expected=spec(mask,a,b);
    if(!eq(expected,candidate(mask,a,b,"")))throw Error("reference disagreement");
    checks++;if(expected.accepted)accepted++;
    for(const m of mutations)if(!eq(expected,candidate(mask,a,b,m)))kills[m]++;
  }
  // Exhaust provenance combinations with canonical valid signatures, and
  // exhaust signature products with valid provenance plus each single defect.
  for(let mask=0;mask<=full;mask++)check(mask,sigs[0],sigs[0]);
  for(const a of sigs)for(const b of sigs){
    check(full,a,b);
    for(let i=0;i<gates.length;i++)check(full^(1<<i),a,b);
  }
  if(checks!==4096+64*64*13||accepted!==13||Object.values(kills).some(n=>n===0))throw Error("incomplete mutation coverage");
  return {checks,accepted,rejected:checks-accepted,kills,scope:"bounded abstract reference, not implementation proof"};
}
console.log(JSON.stringify(verifyActorContractWitness()));
