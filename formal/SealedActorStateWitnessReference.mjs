// Abstract compiler-owned sealed-state obligations (#1694). Finite specification only.
function verifySealedStateWitness() {
  // Two required names, absent or four exact (type,binding) combinations.
  // State: absent, initialized local, uninitialized local, or initialized
  // wrong package/namespace/actor/inline origin. No claim about codegen.
  const reqs=[null,{type:"int",binding:"let"},{type:"int",binding:"val"},{type:"bool",binding:"let"},{type:"bool",binding:"val"}];
  const fields=[null];
  for(const origin of ["sealed","package","namespace","actor","inline"]){
    for(const r of reqs.slice(1))fields.push({...r,origin,initialized:true});
  }
  for(const r of reqs.slice(1))fields.push({...r,origin:"sealed",initialized:false});
  const mutations=["ignoreType","ignoreBinding","ignoreInitialization","ignoreOwner","ignoreDuplicates","ignoreMethodCollision","projectPrivateFields","grantRuntimeAuthority"];
  const counts=Object.fromEntries(mutations.map(m=>[m,0]));
  const result=(accepted,projection=0,runtime=false)=>({accepted,projection,runtime});
  function spec(r,f,duplicate,collision) {
    for(let i=0;i<2;i++){
      if(r[i]===0)continue;
      if((duplicate|collision)&(1<<i))return result(false);
      // Encoding 1..4 is precisely a local initialized field of same shape.
      if(f[i]!==r[i])return result(false);
    }
    return result(true);
  }
  function candidate(r,f,duplicate,collision,mutant) {
    const requirements=new Map();
    const storage=new Map();
    const names=["x","ready"];
    for(let i=0;i<2;i++){
      if(r[i])requirements.set(names[i],reqs[r[i]]);
      if(f[i])storage.set(names[i],fields[f[i]]);
    }
    for(const [name,shape] of requirements){
      const bit=1<<names.indexOf(name);
      if(mutant!=="ignoreDuplicates"&&(duplicate&bit))return result(false);
      if(mutant!=="ignoreMethodCollision"&&(collision&bit))return result(false);
      const field=storage.get(name);
      if(!field)return result(false);
      if(mutant!=="ignoreOwner"&&field.origin!=="sealed")return result(false);
      if(mutant!=="ignoreInitialization"&&!field.initialized)return result(false);
      if(mutant!=="ignoreType"&&field.type!==shape.type)return result(false);
      if(mutant!=="ignoreBinding"&&field.binding!==shape.binding)return result(false);
    }
    return result(true,mutant==="projectPrivateFields"?requirements.size:0,mutant==="grantRuntimeAuthority");
  }
  const eq=(a,b)=>a.accepted===b.accepted&&a.projection===b.projection&&a.runtime===b.runtime;
  let checks=0,accepted=0,rejected=0,nonemptyAccepted=0;
  for(let a=0;a<5;a++)for(let b=0;b<5;b++)
    for(let x=0;x<fields.length;x++)for(let y=0;y<fields.length;y++)
      for(let d=0;d<4;d++)for(let c=0;c<4;c++){
        const r=[a,b],f=[x,y],expected=spec(r,f,d,c);
        if(!eq(expected,candidate(r,f,d,c,"")))throw Error("sealed-state witness mismatch");
        checks++;
        if(expected.accepted){accepted++;if(a||b)nonemptyAccepted++;}else rejected++;
        for(const m of mutations)if(!eq(expected,candidate(r,f,d,c,m)))counts[m]++;
      }
  if(checks!==250000||!nonemptyAccepted||!rejected||Object.values(counts).some(x=>x===0))throw Error("incomplete witness/mutation coverage");
  return {checks,accepted,rejected,nonemptyAccepted,mutants:counts};
}
console.log(JSON.stringify(verifySealedStateWitness()));
