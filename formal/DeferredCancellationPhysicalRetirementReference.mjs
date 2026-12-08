// Bounded atomic publication model extending conformance #1420: physical release may succeed or fail.
// Assumes one normal publisher attempts after release, one cancellation admission and one hook;
// no JVM memory-order, deadline, arbitrary producer, or runtime-refinement proof.
function verify(){
 const initial={physical:0,publisher:0,sampled:false,cancel:0,requested:false,terminal:"pending",receipts:0};
 const actions=["startRelease","releaseOk","releaseFailed","sample","publish","request","hook"];
 function step(s,a,mode){
  const t={...s}, ready=s.physical>=2, canPublish=ready||mode==="earlyPublish";
  const settle=(requestAware)=>{
   if(s.terminal!=="pending"&&mode!=="doubleReceipt")return;
   if(!requestAware&&s.requested)return;
   t.terminal=s.physical===3&&mode!=="hideFailure"?"quarantine":requestAware?"cancelled":"success";t.receipts++;
  };
  if(a==="startRelease"&&s.physical===0)t.physical=1;
  else if(a==="releaseOk"&&s.physical===1)t.physical=2;
  else if(a==="releaseFailed"&&s.physical===1)t.physical=3;
  else if(a==="sample"&&s.publisher===0&&canPublish){t.publisher=1;t.sampled=s.requested;}
  else if(a==="publish"&&s.publisher===1){t.publisher=2;settle(s.sampled);}
  else if(a==="request"&&s.cancel===0){t.cancel=1;if(s.terminal==="pending")t.requested=true;}
  else if(a==="hook"&&s.cancel===1){t.cancel=2;if(s.requested&&canPublish&&mode!=="noRetry")settle(true);}
  else return null;
  return t;
 }
 function walk(mode){
  const queue=[initial], seen=new Set([JSON.stringify(initial)]), report={states:0,edges:0,dead:0,unsafe:0,success:0,cancelled:0,quarantine:0};
  for(let i=0;i<queue.length;i++){
   const s=queue[i];report.states++;
   if(s.receipts>1||(s.terminal!=="pending"&&(s.physical<2||(s.physical===3&&s.terminal!=="quarantine")||(s.terminal==="success"&&s.requested))))report.unsafe++;
   if(s.physical>=2&&s.publisher===2&&s.cancel===2){if(s.terminal==="pending")report.dead++;else report[s.terminal]++;}
   for(const a of actions){const t=step(s,a,mode);if(!t)continue;report.edges++;const key=JSON.stringify(t);if(!seen.has(key)){seen.add(key);queue.push(t);}}
  }
  return report;
 }
 const candidate=walk("none"), controls={};
 if(candidate.dead||candidate.unsafe||!candidate.success||!candidate.cancelled||!candidate.quarantine)throw Error(JSON.stringify(candidate));
 for(const m of ["noRetry","earlyPublish","hideFailure","doubleReceipt"]){const r=walk(m);if(!r.dead&&!r.unsafe)throw Error("surviving mutant "+m);controls[m]={dead:r.dead,unsafe:r.unsafe};}
 return {candidate,controls};
}
const result=verify();
if(JSON.stringify(result)!=="{\"candidate\":{\"states\":40,\"edges\":51,\"dead\":0,\"unsafe\":0,\"success\":1,\"cancelled\":2,\"quarantine\":3},\"controls\":{\"noRetry\":{\"dead\":2,\"unsafe\":0},\"earlyPublish\":{\"dead\":0,\"unsafe\":27},\"hideFailure\":{\"dead\":0,\"unsafe\":9},\"doubleReceipt\":{\"dead\":0,\"unsafe\":2}}}")throw Error('census changed');
console.log(JSON.stringify(result));
