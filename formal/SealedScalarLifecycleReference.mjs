// Bounded two-segment reference, not a Java implementation refinement or scheduler proof.
function verifySealedScalarLifecycle(){
 // Two logical segments, nonqueueing loans, one mutable scalar and one immutable scalar.
 const initial={loans:[0,0],retired:false,quiesced:false,reclaimed:false,letValue:0,valValue:0};
 const actions=[{kind:"stop"},{kind:"quiesce"}];
 for(let i=0;i<2;i++){
  for(const kind of ["readLoan","writeLoan","release"])actions.push({kind,i});
  for(const kind of ["read","writeLet","writeVal"])
   for(const authority of ["current","stale","foreign"])actions.push({kind,i,authority});
 }
 function step(s,a,mutant=""){
  const n={...s,loans:[...s.loans]};let accepted=false;
  if(a.kind==="stop"||a.kind==="quiesce"){n.retired=true;if(a.kind==="quiesce")n.quiesced=true;accepted=true}
  else if(a.kind==="release"){if(n.loans[a.i]){n.loans[a.i]=0;accepted=true}}
  else if(a.kind==="readLoan"||a.kind==="writeLoan"){
   const write=a.kind==="writeLoan";
   if((!s.retired||mutant==="admitAfterStop")&&!s.reclaimed&&!s.loans[a.i]&&
     (mutant==="overlapWriter"||(!s.loans.includes(2)&&(!write||s.loans.every(x=>x===0))))){
    n.loans[a.i]=write?2:1;accepted=true;
   }
  }else{
   const write=a.kind!=="read";
   const validAuthority=a.authority==="current"||mutant==="ignoreStale"&&a.authority==="stale"||mutant==="ignoreForeign"&&a.authority==="foreign";
   if((!s.retired||mutant==="accessAfterStop")&&!s.reclaimed&&validAuthority&&s.loans[a.i]&&
      (!write||s.loans[a.i]===2||mutant==="readerWrites")&&
      (a.kind!=="writeVal"||mutant==="mutableVal")){
    accepted=true;
    if(a.kind==="writeLet")n.letValue=1-s.letValue;
    if(a.kind==="writeVal")n.valValue=1-s.valValue;
   }
  }
  if(n.retired&&(n.quiesced||mutant==="earlyReclaim")&&(n.loans.every(x=>x===0)||mutant==="reclaimActive"))n.reclaimed=true;
  return {n,accepted};
 }
 function violation(s,a,{n,accepted}){
  if(n.loans.includes(2)&&n.loans.filter(x=>x!==0).length!==1)return "exclusive writer";
  if(n.valValue!==0)return "immutable scalar";
  if(n.reclaimed&&(!n.retired||!n.quiesced||n.loans.some(Boolean)))return "premature reclaim";
  if(s.reclaimed&&!n.reclaimed)return "reclaim monotonicity";
  if(s.retired&&!n.retired)return "retirement monotonicity";
  if(accepted&&["readLoan","writeLoan"].includes(a.kind)&&s.retired)return "retired admission";
  if(accepted&&["read","writeLet","writeVal"].includes(a.kind)){
   if(s.retired||s.reclaimed||a.authority!=="current"||!s.loans[a.i])return "unauthorized access";
   if(a.kind!=="read"&&s.loans[a.i]!==2)return "read-only mutation";
   if(a.kind==="writeVal")return "immutable admission";
  }
  if(n.letValue!==s.letValue&&!(accepted&&a.kind==="writeLet"))return "unattributed change";
  return "";
 }
 function explore(mutant=""){
  const queue=[{s:initial,trace:[]}],seen=new Set([JSON.stringify(initial)]);let transitions=0;
  const covers={concurrentReaders:false,exclusiveWriter:false,mutableWrite:false,retiredLive:false,reclaimed:false};
  for(let k=0;k<queue.length;k++){
   const {s,trace}=queue[k];for(const a of actions){
    const out=step(s,a,mutant);transitions++;
    const why=violation(s,a,out);if(why)return {why,trace:[...trace,a]};
    const n=out.n,key=JSON.stringify(n);
    if(n.loans.every(x=>x===1))covers.concurrentReaders=true;
    if(n.loans.includes(2))covers.exclusiveWriter=true;
    if(n.letValue!==s.letValue)covers.mutableWrite=true;
    if(n.retired&&n.loans.some(Boolean))covers.retiredLive=true;
    if(n.reclaimed)covers.reclaimed=true;
    if(!seen.has(key)){seen.add(key);queue.push({s:n,trace:[...trace,a]})}
   }
  }
  return {states:seen.size,transitions,covers};
 }
 const reference=explore();
 if(reference.why||Object.values(reference.covers).some(x=>!x))throw Error("reference safety or coverage failed");
 const mutants={};
 for(const m of ["overlapWriter","mutableVal","admitAfterStop","accessAfterStop","ignoreStale","ignoreForeign","readerWrites","earlyReclaim","reclaimActive"]){
  const result=explore(m);if(!result.why)throw Error("surviving mutant "+m);mutants[m]=result;
 }
 return {reference,mutants};
}
console.log(JSON.stringify(verifySealedScalarLifecycle()));
