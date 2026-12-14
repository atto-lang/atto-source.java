// Reference admission model for review #1742. No network, transfer, live authorization,
// policy changes, or claim of implementation refinement. All booleans represent
// trusted observations; actual check/fetch atomicity and TOCTOU remain assumptions.
function verifyAdmissionReference(){
 const fields=["publicAtCheck","publicAtFetch","privateAtCheck","privateAtFetch","repoIdMatches","headMatches","treeMatches","carrierIsolated","runnerStepful","noCredentials","protectedMain","exactApproval","carrierApproved","planMatches","unusedGrant"];
 const requiredCommon=["repoIdMatches","headMatches","treeMatches","carrierIsolated","runnerStepful","noCredentials"];
 const requiredPrivate=["protectedMain","exactApproval","carrierApproved","planMatches","unusedGrant"];
 function gate(s,mutation="none"){
  if(!requiredCommon.every(k=>k===mutation||s[k]))return "deny";
  if(s.publicAtCheck && (s.publicAtFetch||mutation==="publicAtFetch") && !s.privateAtCheck && !s.privateAtFetch)return "public";
  if(s.privateAtCheck&&s.privateAtFetch&&!s.publicAtCheck&&!s.publicAtFetch&&requiredPrivate.every(k=>k===mutation||s[k]))return "private";
  return "deny";
 }
 function violations(s,decision){
  const result=[];
  if(decision!=="deny"&&!requiredCommon.every(k=>s[k]))result.push("common");
  if(decision==="public"&&!(s.publicAtCheck&&s.publicAtFetch&&!s.privateAtCheck&&!s.privateAtFetch))result.push("public-visibility");
  if(decision==="private"&&!(s.privateAtCheck&&s.privateAtFetch&&!s.publicAtCheck&&!s.publicAtFetch&&requiredPrivate.every(k=>s[k])))result.push("private-grant");
  return result;
 }
 const mutations=["headMatches","treeMatches","repoIdMatches","carrierIsolated","runnerStepful","noCredentials","publicAtFetch",...requiredPrivate];
 const witness=Object.fromEntries(mutations.map(k=>[k,0]));let counts={deny:0,public:0,private:0};
 for(let n=0;n<2**fields.length;n++){
  const s=Object.fromEntries(fields.map((k,i)=>[k,!!(n&(1<<i))]));
  const d=gate(s);counts[d]++;
  if(violations(s,d).length)throw Error("baseline violation");
  for(const m of mutations)if(violations(s,gate(s,m)).length)witness[m]++;
 }
 if(!counts.public||!counts.private||Object.values(witness).some(n=>n===0))throw Error("vacuous proof or mutation");
 // A successful private handoff consumes its grant; a second request must deny.
 const accepted=Object.fromEntries(fields.map(k=>[k,true]));accepted.publicAtCheck=false;accepted.publicAtFetch=false;
 if(gate(accepted)!=="private"||gate({...accepted,unusedGrant:false})!=="deny")throw Error("grant replay");
 return {states:2**fields.length,counts,mutations:witness,replay:"denied"};
}
console.log(JSON.stringify(verifyAdmissionReference()));
