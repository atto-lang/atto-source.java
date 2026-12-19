// Abstract bounded reference: two tasks, one local queue, shared queue, STOP/drain.
// Not Java correspondence, graceful shutdown, startup failure, or liveness proof.
function verify(){
 const init={stop:false,drained:false,exited:false,slots:2,items:[0,0]};
 // 0 unsubmitted; 1 local; 2 shared; 3 claimed; 4 ran; 5 returned; 6 rejected; 7 lost.
 const actions=[{op:"stop"},{op:"drain"},{op:"exit"},...[0,1].flatMap(i=>["local","shared","claim","finish"].map(op=>({op,i})))];
 function step(s,a,m=""){
  const t={...s,items:[...s.items]},x=t.items[a.i];
  if(a.op==="stop"){if(s.stop)return null;t.stop=true;}
  else if(a.op==="drain"){if(!s.stop||s.drained)return null;t.drained=true;for(let i=0;i<2;i++)if(t.items[i]===1||t.items[i]===2){t.items[i]=5;t.slots++;}}
  else if(a.op==="exit"){if(s.exited)return null;t.exited=true;for(let i=0;i<2;i++)if(t.items[i]===1){if(!s.stop)t.items[i]=2;else if(m==="discardOnStop"){t.items[i]=7;t.slots++;}}}
  else if(a.op==="local"||a.op==="shared"){
   if(x!==0)return null;
   if(s.stop&&m!=="lateAdmission"){t.items[a.i]=6;return t;}
   if(s.slots===0)return null;
   t.items[a.i]=a.op==="local"&&!s.exited?1:2;t.slots--;
  }else if(a.op==="claim"){
   if(x!==1&&x!==2)return null;
   t.items[a.i]=3;t.slots++; // models a prechecked worker racing STOP and drain
  }else if(a.op==="finish"){
   if(x!==3)return null;t.items[a.i]=4;
  }else throw Error("unknown action");
  return t;
 }
 function violation(s){
  if(s.items.includes(7))return "accepted task lost";
  const queued=s.items.filter(x=>x===1||x===2).length;
  if(s.slots!==2-queued)return "queue permit conservation";
  if(s.drained&&queued)return "queue publication after final drain";
  return "";
 }
 function explore(m=""){
  const seen=new Set([JSON.stringify(init)]),q=[{s:init,trace:[]}];let edges=0;
  const covers={local:false,shared:false,ran:false,returned:false,rejected:false,handoff:false,claimedAfterStop:false};
  for(let k=0;k<q.length;k++){const {s,trace}=q[k];for(const a of actions){const t=step(s,a,m);if(!t)continue;edges++;const why=violation(t);if(why)return {why,trace:[...trace,a]};
    for(const [name,num] of [["local",1],["shared",2],["ran",4],["returned",5],["rejected",6]])if(t.items.includes(num))covers[name]=true;
    if(a.op==="exit"&&!s.stop&&s.items.includes(1)&&t.items.includes(2))covers.handoff=true;
    if(a.op==="claim"&&s.stop)covers.claimedAfterStop=true;
    const key=JSON.stringify(t);if(!seen.has(key)){seen.add(key);q.push({s:t,trace:[...trace,a]});}
  }}
  return {states:q.length,edges,covers};
 }
 const reference=explore();
 if(reference.why||!Object.values(reference.covers).every(Boolean))throw Error("reference or coverage failed");
 const mutants={discardOnStop:explore("discardOnStop"),lateAdmission:explore("lateAdmission")};
 if(Object.values(mutants).some(m=>!m.why))throw Error("surviving mutant");
 return {reference,mutants};
}
console.log(JSON.stringify(verify()));
