// Bounded sequentially consistent abstraction: two already-admitted worker obligations, two one-shot waiters.
// Publication and arm are atomic abstractions, delivery is separate. No JVM weak-memory, scheduler refinement,
// physical-resource ownership, or fairness proof. Constructive drain assumes eventual completion and delivery.
function explore(mutant="correct"){
 const initial=[0,0,0,0,0,0]; // closed, published, cancelled bits, settled bits, waiter A/B
 // Waiters: 0 idle, 1 observed not published, 2 parked, 3 ready, 4 delivered.
 const events=["close","publish","cancel0","cancel1","settle0","settle1","observe0","observe1","arm0","arm1","deliver0","deliver1"];
 function step(s,e){
  const t=s.slice(), i=Number(e.slice(-1)), bit=1<<i, w=4+i;
  if(e==="close"){if(s[0])return null;t[0]=1;}
  else if(e==="publish"){if(!s[0]||s[1]||(s[3]!==3&&mutant!=="early_publish"))return null;t[1]=1;for(let j=4;j<6;j++)if(s[j]===2&&mutant!=="lost_notification")t[j]=3;}
  else if(e.startsWith("cancel")){if((s[2]|s[3])&bit)return null;t[2]|=bit;if(mutant==="cancel_settles")t[3]|=bit;}
  else if(e.startsWith("settle")){if(s[3]&bit)return null;t[3]|=bit;}
  else if(e.startsWith("observe")){if(s[w]!==0)return null;t[w]=s[1]?3:1;}
  else if(e.startsWith("arm")){if(s[w]!==1)return null;t[w]=s[1]&&mutant!=="no_recheck"?3:2;}
  else if(e.startsWith("deliver")){if(s[w]!==3)return null;t[w]=4;}
  else throw Error("unknown event");
  return t;
 }
 function check(s,t,e){
  if(t[1]&&(!t[0]||t[3]!==3))throw Error("premature publication");
  if(!e.startsWith("settle")&&s[3]!==t[3])throw Error("completion without settlement");
  if((s[3]&t[3])!==s[3]||s[1]>t[1])throw Error("nonmonotonic state");
  for(let j=4;j<6;j++){
   if(t[j]>=3&&!t[1])throw Error("premature wake");
   if(t[1]&&t[j]===2)throw Error("lost wake");
   if(t[j]<s[j])throw Error("duplicate waiter lifecycle");
   if(t[j]===4&&s[j]!==4&&(s[j]!==3||e!==`deliver${j-4}`))throw Error("invalid delivery");
  }
 }
 const states=[initial], paths=[[]], seen=new Set([initial.join(",")]);let edges=0,denied=0,drains=0;
 for(let i=0;i<states.length;i++){
  const s=states[i];
  for(const e of events){const t=step(s,e);if(!t){denied++;continue;}edges++;try{check(s,t,e);}catch(err){return {counterexample:[...paths[i],e],reason:err.message};}const k=t.join(",");if(!seen.has(k)){seen.add(k);states.push(t);paths.push([...paths[i],e]);}}
  if(mutant==="correct"){
   let d=s;for(const e of ["close","settle0","settle1","publish","observe0","observe1","arm0","arm1","deliver0","deliver1"]){const t=step(d,e);if(t){check(d,t,e);d=t;}}
   if(d[1]!==1||d[4]!==4||d[5]!==4)throw Error("no constructive drain");
   drains++;
  }
 }
 return {states:states.length,edges,denied,drains};
}
function run(){
 const baseline=explore();
 const expected={states:352,edges:1092,denied:3132,drains:352};
 for(const k of Object.keys(expected))if(baseline[k]!==expected[k])throw Error("census mismatch "+k);
 const mutants=Object.fromEntries(["early_publish","lost_notification","cancel_settles","no_recheck"].map(m=>[m,explore(m)]));
 for(const [m,r] of Object.entries(mutants))if(!r.counterexample)throw Error("surviving mutant "+m);
 return {baseline,mutants};
}
console.log(JSON.stringify(run()));
