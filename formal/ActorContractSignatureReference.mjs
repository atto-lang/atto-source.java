// Bounded independent admission reference. Abstract booleans, not Java refinement,
// body verification, authenticated provenance, or runtime/guest proof.
function verifyActorSignatureReference(){
 const keys=["samePackage","sameNamespace","sameActorIdentity","sameActorUnit","actorOnlyContract","publicMethod","validScalarSignature","sameSignature","uniqueSlot","supportedContractShape","localRoot","visibilitySafe"];
 const deny=new Set(keys);
 const allowed=(s,omit="")=>keys.every(k=>k===omit||s[k]);
 const oracle=s=>{const violations=new Set();for(const k of deny)if(s[k]===false)violations.add(k);return violations.size===0};
 const detected=Object.fromEntries(keys.map(k=>[k,0]));let checked=0,accepted=0,bodyVariants=0;
 for(let i=0;i<2**keys.length;i++){
  const s=Object.fromEntries(keys.map((k,j)=>[k,Boolean(i&(1<<j))]));
  const expected=oracle(s);
  if(allowed(s)!==expected)throw Error("admission mismatch "+i);
  checked++;if(expected)accepted++;
  for(const k of keys)if(allowed(s,k)!==expected)detected[k]++;
  // Static evidence is invariant under unexamined body state; never grants authority.
  for(const bodyChecked of [false,true]){
   const witness=Object.freeze({signature:allowed(s),bodyCertified:false,runtimeAuthority:false});
   if(witness.signature!==expected||witness.bodyCertified||witness.runtimeAuthority)throw Error("authority widened");
   bodyVariants++;
  }
 }
 // Slot uniqueness is nominal name/arity, not merely arity, and not return type.
 const slots=[["read",0],["read",1],["write",0],["write",1]];
 let slotPairs=0,duplicatePairs=0;
 for(const a of slots)for(const b of slots){
  const admitted=new Set([a.join("/"),b.join("/")]).size===2;
  const distinct=a[0]!==b[0]||a[1]!==b[1];
  if(admitted!==distinct)throw Error("slot identity mismatch");
  slotPairs++;if(!admitted)duplicatePairs++;
 }
 if(checked!==4096||accepted!==1||bodyVariants!==8192||slotPairs!==16||duplicatePairs!==4||Object.values(detected).some(n=>n!==1))throw Error("nonvacuity/mutation coverage");
 return {checked,accepted,bodyVariants,slotPairs,duplicatePairs,detected};
}
console.log(JSON.stringify(verifyActorSignatureReference()));
