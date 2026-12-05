// Portable abstract sequential contract; depth bound 3, two invocations, no quota or concurrency semantics.
// Frame charges are illustrative, not a physical allocation ABI. Not a backend refinement proof.
function run(){
 const widths=[7,13],ops=['push7','push13','pop','suspend','resume','finish','cancel'];
 const stacks=[[64],...widths.map(x=>[64,x]),...widths.flatMap(x=>widths.map(y=>[64,x,y]))];
 const states=[{phase:'retired',frames:[]},...stacks.flatMap(frames=>['running','suspended'].map(phase=>({phase,frames})))];
 const bytes=s=>s.frames.reduce((a,b)=>a+b,0);
 const eq=(a,b)=>a.phase===b.phase&&a.frames.length===b.frames.length&&a.frames.every((v,i)=>v===b.frames[i]);
 const assert=(ok,msg)=>{if(!ok)throw Error(msg)};
 function step(s,op){
  const active=s.phase==='running',f=s.frames;
  if(op==='cancel')return {phase:'retired',frames:[]};
  if(op==='resume')return s.phase==='suspended'?{phase:'running',frames:f}:null;
  if(!active)return null;
  if(op==='suspend')return {phase:'suspended',frames:f};
  if(op==='finish')return f.length===1?{phase:'retired',frames:[]}:null;
  if(op==='pop')return f.length>1?{phase:'running',frames:f.slice(0,-1)}:null;
  return f.length<3?{phase:'running',frames:[...f,op==='push7'?7:13]}:null;
 }
 // Independent admission/charge table; checks both total and non-target frame condition.
 function spec(s,op){
  const d=s.frames.length,p=s.phase;
  const admit={push7:p==='running'&&d<3,push13:p==='running'&&d<3,pop:p==='running'&&d>1,suspend:p==='running',resume:p==='suspended',finish:p==='running'&&d===1,cancel:true}[op];
  const delta={push7:7,push13:13,pop:-s.frames[d-1],suspend:0,resume:0,finish:-64,cancel:-bytes(s)}[op];
  const phase={push7:'running',push13:'running',pop:'running',suspend:'suspended',resume:'running',finish:'retired',cancel:'retired'}[op];
  return {admit,delta,phase};
 }
 let edges=0,denied=0,accepted=0;
 const controls={releaseOnSuspend:0,cancelOnlyTop:0,finishWithChild:0,foreignRetirement:0};
 for(const a of states)for(const b of states)for(const target of [0,1])for(const op of ops){
  const before=[a,b],s=before[target],other=before[1-target],out=step(s,op),expected=spec(s,op);
  assert((out!==null)===expected.admit,'admission');
  const after=before.slice();if(out!==null){after[target]=out;accepted++;assert(out.phase===expected.phase,'phase');assert(states.some(t=>eq(t,out)),'closure');}else denied++;
  assert(eq(after[1-target],other),'foreign state');
  assert(after.reduce((v,x)=>v+bytes(x),0)-before.reduce((v,x)=>v+bytes(x),0)===(expected.admit?expected.delta:0),'accounting');
  if(op==='suspend'&&expected.admit&&bytes(s)>0)controls.releaseOnSuspend++;
  if(op==='cancel'&&s.frames.length>1)controls.cancelOnlyTop++;
  if(op==='finish'&&s.phase==='running'&&s.frames.length>1)controls.finishWithChild++;
  if(op==='cancel'&&bytes(other)>0)controls.foreignRetirement++;
  edges++;
 }
 assert(edges===3150&&accepted+denied===edges,'inventory');
 assert(Object.values(controls).every(v=>v>0),'negative controls');
 return {localStates:states.length,productStates:states.length**2,edges,accepted,denied,mutationWitnessOpportunities:controls};
}
console.log('NESTED_FRAME_REFERENCE_PASS '+JSON.stringify(run()));
