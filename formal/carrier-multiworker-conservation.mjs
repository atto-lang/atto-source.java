// Bounded abstract carrier admission/STOP model: two workers, two stop callers,
// three unique tasks, two permits. Poll and permit release are separate actions.
// A worker may poll after STOP if it observed a non-STOP state first.
// Safety only: no Java memory-model refinement, fairness, or liveness claim.
import assert from 'node:assert/strict';

const NEW=0, REJECTED=1, L0=2, L1=3, SHARED=4;
const CLAIM0=5, CLAIM1=6, READY0=7, READY1=8;
const DRAIN0=9, DRAIN1=10, RETIRE0=11, RETIRE1=12;
const RAN=13, RETURN0=14, RETURN1=15, LOST=16;
const RUN=0, GRACE=1, STOP=2;
const IDLE=0, ARMED=1, EXITED=2;
const UNCALLED=0, ACTIVE=1, RETURNED=2;
const CAPACITY=2, TASKS=3;
const queued=t=>t>=L0&&t<=SHARED;
const workerOwns=(t,w)=>t===CLAIM0+w||t===READY0+w;
const callerOwns=(t,c)=>t===DRAIN0+c||t===RETIRE0+c;
const held=t=>queued(t)||t===CLAIM0||t===CLAIM1||t===DRAIN0||t===DRAIN1;
const initial={mode:RUN,worker:[IDLE,IDLE],caller:[UNCALLED,UNCALLED],task:Array(TASKS).fill(NEW),accepted:0,ran:0,returned:0,used:0};
const copy=s=>({...s,worker:[...s.worker],caller:[...s.caller],task:[...s.task]});
const key=s=>JSON.stringify(s);
const count=(a,p)=>a.filter(p).length;
const bit=(mask,i)=>(mask>>i)&1;
const ops=[['grace'],...Array.from({length:2},(_,w)=>['arm','disarm','exit','stop','finish'].map(a=>[a,w])).flat(),...Array.from({length:TASKS},(_,i)=>[['admit',i,0],['admit',i,1],['admit',i,2],['reject',i],...Array.from({length:2},(_,w)=>['claim','worker-release','run','drain','drain-release','retire'].map(a=>[a,i,w])).flat()]).flat()];

function invariant(s){
  if(s.used<0||s.used>CAPACITY||s.used!==count(s.task,held))return false;
  if(s.caller.includes(RETURNED)&&s.task.some(queued))return false;
  for(let w=0;w<2;w++){
    const owned=count(s.task,t=>workerOwns(t,w));
    if(owned>1||(s.worker[w]!==IDLE&&owned))return false;
    if(s.caller[w]===RETURNED&&s.task.some(t=>callerOwns(t,w)))return false;
    if(s.worker[w]===EXITED&&s.mode!==STOP&&s.task.includes(L0+w))return false;
  }
  for(let i=0;i<TASKS;i++){
    const t=s.task[i];
    const live=queued(t)||[CLAIM0,CLAIM1,READY0,READY1,DRAIN0,DRAIN1,RETIRE0,RETIRE1].includes(t);
    const ran=bit(s.ran,i),returned=bit(s.returned,i);
    if(bit(s.accepted,i)!==Number(live)+ran+returned||ran!==Number(t===RAN)||returned!==Number(t===RETURN0||t===RETURN1))return false;
  }
  return true;
}
function step(s,[op,i,w],mut=''){
  const n=copy(s),t=s.task[i];
  switch(op){
    case 'admit':
      if(t!==NEW||s.used===CAPACITY||(s.mode!==RUN&&!(mut==='lateAdmission'&&s.caller.includes(RETURNED))))return null;
      n.task[i]=w===2||s.worker[w]===EXITED?SHARED:L0+w;n.accepted|=1<<i;n.used++;break;
    case 'reject':if(t!==NEW||(s.mode===RUN&&s.used<CAPACITY))return null;n.task[i]=REJECTED;break;
    case 'grace':if(s.mode!==RUN)return null;n.mode=GRACE;break;
    case 'stop':
      if(s.caller[i]!==UNCALLED)return null;n.mode=STOP;n.caller[i]=ACTIVE;
      if(mut==='loseClaim')for(let j=0;j<TASKS;j++)if([CLAIM0,CLAIM1,READY0,READY1].includes(n.task[j])){if(held(n.task[j]))n.used--;n.task[j]=LOST;}
      break;
    case 'arm':if(s.mode===STOP||s.worker[i]!==IDLE||s.task.some(t=>workerOwns(t,i)))return null;n.worker[i]=ARMED;break;
    case 'disarm':if(s.worker[i]!==ARMED)return null;n.worker[i]=IDLE;break;
    case 'claim':if(s.worker[w]!==ARMED||!queued(t))return null;n.worker[w]=IDLE;n.task[i]=CLAIM0+w;break;
    case 'worker-release':if(t!==CLAIM0+w)return null;n.task[i]=READY0+w;n.used--;break;
    case 'run':if(t!==READY0+w)return null;n.task[i]=RAN;n.ran|=1<<i;break;
    case 'exit':
      // Abstract retirement boundary (including exceptional worker exit).
      if(s.worker[i]!==IDLE||s.task.some(t=>workerOwns(t,i)))return null;
      n.worker[i]=EXITED;
      for(let j=0;j<TASKS;j++)if(n.task[j]===L0+i){
        if(s.mode!==STOP){n.task[j]=SHARED;if(mut==='handoffReleasesPermit')n.used--;}
        else if(mut==='dropLocalOnStopExit'){n.task[j]=LOST;n.used--;}
      }break;
    case 'drain':if(s.mode!==STOP||s.caller[w]!==ACTIVE||!queued(t))return null;n.task[i]=DRAIN0+w;break;
    case 'drain-release':if(t!==DRAIN0+w)return null;n.task[i]=RETIRE0+w;n.used--;break;
    case 'retire':if(t!==RETIRE0+w)return null;n.task[i]=RETURN0+w;n.returned|=1<<i;if(mut==='duplicateReceipt')n.ran|=1<<i;break;
    case 'finish':
      if(s.caller[i]!==ACTIVE||(s.task.some(queued)&&mut!=='earlyReturn')||(s.task.some(t=>callerOwns(t,i))&&mut!=='returnBeforeReceipt'))return null;
      n.caller[i]=RETURNED;break;
    default:throw Error(op);
  }
  return n;
}
const mutants=['lateAdmission','loseClaim','handoffReleasesPermit','dropLocalOnStopExit','duplicateReceipt','earlyReturn','returnBeforeReceipt'];
const witnesses=new Map();
const states=[initial],index=new Map([[key(initial),0]]),parents=[null];
let edges=0,attempts=0,postStopClaims=0,dualWorkerClaims=0,dualDrainers=0,transientRelease=0,returnedWithOtherReceipt=0;
for(let j=0;j<states.length;j++){
  const s=states[j];assert.ok(invariant(s),key(s));
  if([0,1].every(w=>s.task.some(t=>workerOwns(t,w))))dualWorkerClaims++;
  if([0,1].every(c=>s.task.some(t=>callerOwns(t,c))))dualDrainers++;
  if(s.task.some(t=>[CLAIM0,CLAIM1,DRAIN0,DRAIN1].includes(t)))transientRelease++;
  if([0,1].some(c=>s.caller[c]===RETURNED&&s.task.some(t=>callerOwns(t,1-c))))returnedWithOtherReceipt++;
  for(const a of ops){
    attempts++;
    const n=step(s,a);
    if(n){edges++;assert.ok(invariant(n),key({s,a,n}));if(s.mode===STOP&&a[0]==='claim')postStopClaims++;
      const k=key(n);if(!index.has(k)){index.set(k,states.length);states.push(n);parents.push([j,a]);}}
    for(const m of mutants){if(witnesses.has(m))continue;const bad=step(s,a,m);if(bad&&!invariant(bad)){
      const trace=[a];let p=j;while(parents[p]){trace.unshift(parents[p][1]);p=parents[p][0];}witnesses.set(m,trace);
    }}
  }
}
assert.ok(postStopClaims&&dualWorkerClaims&&dualDrainers&&transientRelease&&returnedWithOtherReceipt,'non-vacuous paths required');
assert.deepEqual([...witnesses.keys()].sort(),[...mutants].sort());
console.log('MULTIWORKER_STOP_CONSERVATION_PASS '+JSON.stringify({states:states.length,edges,attempts,postStopClaims,dualWorkerClaims,dualDrainers,transientRelease,returnedWithOtherReceipt,mutants:witnesses.size}));
for(const [mutant,trace] of witnesses)console.log('MUTANT '+mutant+' '+JSON.stringify(trace));
