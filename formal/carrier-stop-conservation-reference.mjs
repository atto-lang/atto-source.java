// Bounded abstract one-worker/two-task conservation reference. Atomic admission and STOP assumed.
// No claim of Java happens-before refinement, lock-free progress, multiple workers, or hard real-time.
function verify() {
  // One worker, two distinct tasks; abstract atomic publication and stop.
  const initial={mode:"RUN",exited:false,drainDone:false,tasks:[{state:"new",accepted:0,ran:0,drained:0},{state:"new",accepted:0,ran:0,drained:0}]};
  const ops=[{op:"grace"},{op:"stop"},{op:"exit"},{op:"finishDrain"},...[0,1].flatMap(i=>["local","shared","claim","run","drain","reject"].map(op=>({op,i})))];
  const queued=x=>x.state==="local"||x.state==="shared";
  const key=JSON.stringify;
  function step(s,a,mut=""){
    const n=JSON.parse(key(s)),t=n.tasks[a.i];
    switch(a.op){
      case "local":case "shared":
        if(t.state!=="new"||(s.mode!=="RUN"&&!(mut==="lateAfterDrain"&&s.drainDone)&&!(mut==="lateGrace"&&s.mode==="GRACE")))return null;
        t.state=a.op;t.accepted=1;break;
      case "reject":if(t.state!=="new"||s.mode==="RUN")return null;t.state="rejected";break;
      case "grace":if(s.mode!=="RUN")return null;n.mode="GRACE";break;
      case "stop":if(s.mode==="STOP")return null;n.mode="STOP";if(mut==="loseClaim")for(const x of n.tasks)if(x.state==="claimed")x.state="lost";break;
      case "claim":if(s.exited||s.mode==="STOP"||!queued(t)||n.tasks.some(x=>x.state==="claimed"))return null;t.state="claimed";break;
      case "run":if(t.state!=="claimed")return null;t.state="ran";t.ran++;break;
      case "exit":
        if(s.exited||s.mode==="RUN"||n.tasks.some(x=>x.state==="claimed")||(s.mode==="GRACE"&&n.tasks.some(queued)))return null;
        n.exited=true;
        if(mut==="dropLocalOnExit"&&s.mode==="STOP")for(const x of n.tasks)if(x.state==="local")x.state="lost";
        break;
      case "drain":if(s.mode!=="STOP"||s.drainDone||!queued(t))return null;t.state="drained";t.drained+=mut==="doubleDrain"?2:1;break;
      case "finishDrain":if(s.mode!=="STOP"||s.drainDone||n.tasks.some(queued))return null;n.drainDone=true;break;
      default:throw Error(a.op);
    }return n;
  }
  function invariant(s){
    if(s.drainDone&&s.tasks.some(queued))return false;
    if(s.exited&&s.tasks.some(x=>x.state==="claimed"))return false;
    if(s.exited&&s.mode==="GRACE"&&s.tasks.some(queued))return false;
    return s.tasks.every(t=>t.accepted===Number(queued(t)||t.state==="claimed")+t.ran+t.drained&&t.ran===Number(t.state==="ran")&&t.drained===Number(t.state==="drained"));
  }
  const queue=[initial],seen=new Set([key(initial)]),mutants={dropLocalOnExit:null,lateAfterDrain:null,lateGrace:null,loseClaim:null,doubleDrain:null};
  let checked=0,accepted=0,claimedAfterStop=0,exitWithLocal=0;
  for(let j=0;j<queue.length;j++){
    const s=queue[j];if(!invariant(s))throw Error("invariant "+key(s));
    if(s.mode==="STOP"&&s.tasks.some(x=>x.state==="claimed"))claimedAfterStop++;
    if(s.exited&&s.mode==="STOP"&&s.tasks.some(x=>x.state==="local"))exitWithLocal++;
    for(const a of ops){
      checked++;const n=step(s,a);
      if(n){accepted++;if(!invariant(n))throw Error("transition "+key({s,a,n}));if(!seen.has(key(n))){seen.add(key(n));queue.push(n)}}
      for(const m of Object.keys(mutants)){if(mutants[m])continue;const bad=step(s,a,m);if(bad&&(!invariant(bad)||((a.op==="local"||a.op==="shared")&&s.mode!=="RUN")))mutants[m]={s,a,bad};}
    }
  }
  if(!claimedAfterStop||!exitWithLocal||Object.values(mutants).some(x=>!x))throw Error("vacuous proof");
  return {states:queue.length,checked,accepted,rejected:checked-accepted,claimedAfterStop,exitWithLocal,mutants:Object.keys(mutants)};
}
const actual=verify();
if(JSON.stringify(actual)!=="{\"states\":192,\"checked\":3072,\"accepted\":401,\"rejected\":2671,\"claimedAfterStop\":20,\"exitWithLocal\":11,\"mutants\":[\"dropLocalOnExit\",\"lateAfterDrain\",\"lateGrace\",\"loseClaim\",\"doubleDrain\"]}")throw Error('coverage changed');
console.log('CARRIER_STOP_CONSERVATION_MODEL_PASS '+JSON.stringify(actual));
