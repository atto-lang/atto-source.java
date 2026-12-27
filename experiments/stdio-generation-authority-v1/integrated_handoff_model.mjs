// Abstract monitor-serialized transition model; one slot, finite generations and serials.
// Not Java implementation refinement, physical quiescence or a weak-memory proof.
function verify(){
 const run=(limit,mutant="")=>{
 const initial={g:0,phase:0,serial:0,carrier:0,nextWait:0,wait:0,retired:false,settled:false};
 const key=s=>JSON.stringify(s),seen=new Set([key(initial)]),todo=[[initial,[]]];
 let transitions=0,identityChecks=0;
 for(let j=0;j<todo.length;j++){
 const [s,trace]=todo[j],e=[];
 const add=(label,f)=>{const t={...s};f(t);e.push([label,t]);};
 const release=t=>{t.wait=0;t.retired=false;t.settled=false;};
 const live=s.phase===1;
 const exact=(d,g,w)=>d===1&&g===s.g&&w!==0&&w===s.wait;
 const accepts=(d,g,w)=>live&&s.wait!==0&&!s.settled&&(mutant==="foreign"||d===1)&&g===s.g&&w===s.wait;
 for(let d=1;d<=2;d++)for(let g=0;g<=limit+1;g++)for(let w=0;w<=limit+1;w++){
 identityChecks++;
 if(accepts(d,g,w)!==(live&&exact(d,g,w)&&!s.settled))return{error:"foreign or stale completion",trace:[...trace,"complete "+[d,g,w].join("/") ]};
 }
 if(s.phase===0&&(s.carrier||s.wait))return{error:"reclaimed with ownership",trace};
 if(s.wait&&s.retired&&s.carrier)return{error:"retired wait retains carrier",trace};
 if(s.wait&&!s.retired&&!s.carrier)return{error:"lost physical ownership",trace};
 if(s.wait&&s.serial>=limit)return{error:"exhausted resume serial",trace};
 if(s.phase===2&&s.wait&&s.retired)return{error:"revoked ready reservation retained",trace};
 if(s.phase===0&&s.g<limit)add("start",t=>{t.g++;t.phase=1;t.serial=0;t.nextWait=0;});
 if(live&&!s.carrier&&!s.wait&&s.serial<limit)add("enter",t=>{t.carrier=++t.serial;});
 if(live&&s.carrier&&!s.wait&&s.nextWait<limit&&(s.serial<limit||mutant==="last-park"))add("park",t=>{t.wait=++t.nextWait;t.retired=false;t.settled=false;});
 if(live&&s.wait&&!s.settled)add("complete",t=>{t.settled=true;});
 if(s.wait&&!s.retired&&s.carrier)add("retire",t=>{t.carrier=0;t.retired=true;if(!live)release(t);});
 if(live&&s.wait&&s.settled&&(s.retired||mutant==="early-dispatch")&&(s.carrier===0||mutant==="early-dispatch")&&s.serial<limit)add("dispatch",t=>{if(mutant!=="claim-gap")t.carrier=++t.serial;release(t);});
 if(s.carrier&&!s.wait)add("exit",t=>{t.carrier=0;});
 if(live)add("revoke",t=>{t.phase=2;if(t.wait&&t.retired)release(t);});
 if(s.phase===2&&!s.wait&&(!s.carrier||mutant==="early-reclaim"))add("reclaim",t=>{t.phase=0;});
 for(const [op,t]of e){
 transitions++;
 if(op==="dispatch"&&(!s.retired||s.carrier||!t.carrier||t.serial!==s.serial+1))return{error:"nonexclusive dispatch claim",trace:[...trace,op]};
 const z=key(t);if(!seen.has(z)){seen.add(z);todo.push([t,[...trace,op]]);}
 }
 }
 return{states:seen.size,transitions,identityChecks};
 };
 const profiles=[1,2,3,4].map(limit=>{const r=run(limit);if(r.error)throw Error(JSON.stringify(r));return{limit,...r};});
 const controls=["foreign","last-park","early-dispatch","claim-gap","early-reclaim"].map(m=>{const r=run(3,m);if(!r.error)throw Error("undetected "+m);return{mutant:m,...r};});
 return{profiles,controls};
}
console.log(JSON.stringify(verify(),null,2));
