// Explicit-state safety model for PR #1492, ActorEventBus.writeReliableReserved.
// Two independent deliveries, each with one reserved slot and payload ref.
// The legacy counterexample is conditional on an exception after a buffered
// channel handoff, before the caller observes successful callback registration.
// The proposed abstraction assumes atomic handoff of cleanup responsibility.
// This is NOT a proof of Java code, OresFuture registration atomicity, liveness,
// partial publication rollback, or real JVM/AOT execution. No OOM guarantee.
// Run: node tests/reliable-pubsub-handoff-model.mjs
function explore(mode, count) {
  // R: reserved; T: retained; P: channel pending; Q: buffered;
  // F: retired; X: aborted after handoff but still buffered.
  const initial = Array.from({length: count}, () => ({phase:"R",slot:1,ref:0}));
  const queue=[{state:initial,trace:[]}], seen=new Set(); let transitions=0, violation=null;
  for(let cursor=0;cursor<queue.length;cursor++){
    const {state,trace}=queue[cursor], key=JSON.stringify(state);
    if(seen.has(key))continue; seen.add(key);
    for(const d of state){
      const expectedSlot=["R","T","P","Q","X"].includes(d.phase)?1:0;
      const expectedRef=["T","P","Q","X"].includes(d.phase)?1:0;
      if(d.slot!==expectedSlot||d.ref!==expectedRef){
        if(!violation)violation={trace,state};
      }
    }
    for(let i=0;i<state.length;i++){
      const d=state[i], next=[];
      const add=(label,phase,slot,ref)=>next.push({label,d:{phase,slot,ref}});
      if(d.phase==="R"){add("retain","T",1,1);add("abort before retain","F",0,0);}
      if(d.phase==="T"){add("fail before handoff","F",0,0);add("handoff pending","P",1,1);add("handoff buffered","Q",1,1);}
      if(d.phase==="P"){add("settle success","Q",1,1);add("cancel or fail","F",0,0);}
      if(d.phase==="Q"){add("consume or drain","F",0,0);
        if(mode==="legacy")add("registration throws after buffered handoff; catch releases","X",0,0);
        else add("post-handoff reporting fails; channel keeps cleanup ownership","X",1,1);
      }
      if(d.phase==="X")add("consume or drain after reporting failure","F",d.slot-1,d.ref-1);
      for(const n of next){
        transitions++; const copy=state.map((x,j)=>j===i?n.d:x);
        if(!seen.has(JSON.stringify(copy)))queue.push({state:copy,trace:[...trace,`${i}:${n.label}`]});
      }
    }
  }
  return {mode,count,states:seen.size,transitions,violation};
}
function check(){
  const legacy=explore("legacy",2), candidate=explore("proposed",2);
  if(!legacy.violation)throw Error("expected post-handoff ownership counterexample");
  if(candidate.violation)throw Error(JSON.stringify(candidate.violation));
  return {legacy,candidate};
}
console.log(JSON.stringify(check(), null, 2));
