// Portable finite access-policy reference. Run: node formal/SealedScalarAccessPolicyReference.mjs
// Intended for cross-backend comparison; model-only evidence, not an implementation proof.
function verify() {
  const keys=["released","retired","reclaimed","generationMatches","ticketHeld","ownerMatches","segmentMatches","mutation","writable","knownField","typeMatches","rebindable"];
  // Abstract predicate derived from SealedActorStateRegion.LoanView.index.
  // No claim of Java memory-model refinement or reachable-state completeness.
  const guards=[
    ["released",s=>!s.released],
    ["retired",s=>!s.retired],
    ["reclaimed",s=>!s.reclaimed],
    ["generation",s=>s.generationMatches],
    ["ticket",s=>s.ticketHeld],
    ["owner",s=>s.ownerMatches],
    ["segment",s=>s.segmentMatches],
    ["writeLoan",s=>!s.mutation||s.writable],
    ["field",s=>s.knownField],
    ["type",s=>s.typeMatches],
    ["immutable",s=>!s.mutation||s.rebindable]
  ];
  function implementation(s,omitted="") {
    return guards.every(([name,p])=>name===omitted||p(s));
  }
  // Independent policy partition: derive authenticated read and write
  // capability sets instead of applying the ordered implementation guards.
  function oracle(s) {
    const live=!([s.released,s.retired,s.reclaimed].includes(true));
    const identity=[s.generationMatches,s.ticketHeld,s.ownerMatches,s.segmentMatches].filter(Boolean).length===4;
    const allowed=new Set();
    if(live&&identity&&s.knownField&&s.typeMatches) {
      allowed.add("read");
      if(s.writable&&s.rebindable) allowed.add("write");
    }
    return allowed.has(s.mutation?"write":"read");
  }
  let cases=0,accepts=0,writes=0;
  const mutants=Object.fromEntries(guards.map(([name])=>[name,0]));
  for(let bits=0;bits<2**keys.length;bits++){
    const s=Object.fromEntries(keys.map((k,i)=>[k,Boolean(bits&(1<<i))]));
    const expected=oracle(s),actual=implementation(s);
    if(actual!==expected)throw Error("policy disagreement: "+JSON.stringify(s));
    if(actual){
      accepts++;
      if(s.mutation){
        writes++;
        if(!s.rebindable||!s.writable)throw Error("immutable or read-only mutation");
      }
    }
    for(const [name] of guards) if(implementation(s,name)!==expected)mutants[name]++;
    cases++;
  }
  for(const [name,count] of Object.entries(mutants)) if(count===0)throw Error("undetected mutant "+name);
  if(cases!==4096||accepts!==5||writes!==1)throw Error("unexpected coverage");
  return {cases,accepts,writes,mutants,scope:"finite Boolean access-policy abstraction; not production refinement, concurrency, or AOT proof"};
}
console.log(JSON.stringify(verify()));
