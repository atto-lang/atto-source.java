// Abstract proposed #547 capability matrix, not current runtime behavior.
// Excludes rt proxy leases, scheduler transitions, JMM and AOT refinement.
function checkAuthority(){
 const kinds=["host","shared","private","untrusted"],ops=["read_frozen","write_own","create_sync_cell","mutate_sync_cell","close_sync_cell","acquire_shared_mutex","transport_shared_mutex"];
 const mutable=new Set(ops.slice(2));let cases=0,allowed=0,denied=0;let mutants=[0,0,0];
 function target(k,mask,local,owner,op){
   if(op==="write_own")return k!=="host"&&owner&&local;
   if(op==="read_frozen")return local&&(mask&1)!==0&&(k==="host"||k==="shared");
   return local&&k==="host"&&(mask&2)!==0&&mutable.has(op);
 }
 for(const k of kinds)for(let mask=0;mask<4;mask++)for(const local of [false,true])for(const owner of [false,true])for(const op of ops){
  const answer=target(k,mask,local,owner,op);
  // Independent partition by principal, operation and provenance.
  const expected=local && (op==="write_own" ? owner&&["shared","private","untrusted"].includes(k) :
   op==="read_frozen" ? mask%2===1&&["host","shared"].includes(k) : mask>=2&&k==="host");
  if(answer!==expected)throw Error("reference policy mismatch");
  if(!local&&answer)throw Error("foreign runtime authority");
  if(k!=="host"&&mutable.has(op)&&answer)throw Error("ambient actor write capability");
  if(k!=="host"&&op==="write_own"&&!owner&&answer)throw Error("foreign actor write");
  cases++;if(answer)allowed++;else denied++;
  if(!answer&&k==="shared"&&local&&mask>=2&&mutable.has(op))mutants[0]++;
  if(!answer&&k==="private"&&local&&mask%2===1&&op==="read_frozen")mutants[1]++;
  if(!answer&&k==="shared"&&!local&&mask%2===1&&op==="read_frozen")mutants[2]++;
 }
 if(cases!==448||mutants.some(n=>n===0))throw Error("vacuous model or mutation controls");
 return {cases,allowed,denied,mutants};
}
const receipt=checkAuthority();
console.log(JSON.stringify(receipt));
