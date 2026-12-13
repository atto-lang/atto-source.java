// Independent executable mutation checks for historical #547 policy only.
// Does not assert the current Java runtime implements the proposed policy.
const kinds=["host","shared","private","untrusted"];
const ops=["read_frozen","write_own","create_sync_cell","mutate_sync_cell","close_sync_cell","acquire_shared_mutex","transport_shared_mutex"];
function oracle(kind,mask,local,owner,op){
  if(!local)return false;
  if(op==="read_frozen")return (kind==="host"||kind==="shared")&&mask%2===1;
  if(op==="write_own")return kind!=="host"&&owner;
  return kind==="host"&&mask>=2;
}
function candidate(kind,mask,local,owner,op,mutant){
  if(!local&&mutant!=="foreign_runtime")return false;
  if(op==="write_own")return kind!=="host"&&(owner||mutant==="foreign_owner");
  if(op==="read_frozen")return Boolean(mask&1)&&(kind==="host"||kind==="shared"||(mutant==="private_read"&&kind==="private"));
  return Boolean(mask&2)&&(kind==="host"||(mutant==="shared_write"&&kind==="shared"));
}
const witnesses={shared_write:0,private_read:0,foreign_runtime:0,foreign_owner:0};
let cases=0,allowed=0;
for(const kind of kinds)for(let mask=0;mask<4;mask++)for(const local of [false,true])for(const owner of [false,true])for(const op of ops){
  const expected=oracle(kind,mask,local,owner,op);
  if(candidate(kind,mask,local,owner,op,"")!==expected)throw Error("baseline mismatch");
  cases++;if(expected)allowed++;
  for(const mutant of Object.keys(witnesses))if(candidate(kind,mask,local,owner,op,mutant)!==expected)witnesses[mutant]++;
}
if(cases!==448||allowed!==40||Object.values(witnesses).some(n=>n===0))throw Error("incomplete mutation coverage");
console.log(JSON.stringify({cases,allowed,denied:cases-allowed,witnesses}));
