// Independent finite-state reference for #1321/#1322. Not Java implementation refinement.
// Three pre-issued tickets, capacity one, waiter budget two; no asynchronous readers or publication lag.
// Each submit uses a distinct payload. Wrong-queue and reused-ticket calls are outside this model.
function verifyBoundedQueue(mutation = "none") {
  const N=3, capacity=1, budget=2;
  const initial={closed:false,loc:Array(N).fill("fresh"),ticket:Array(N).fill("issued"),buffer:[],pending:[],admitted:[],delivered:[]};
  const key=s=>JSON.stringify(s);
  const clone=s=>JSON.parse(key(s));
  const check=(s)=>{
    if(s.buffer.length>capacity||s.pending.length>budget)throw Error("capacity");
    if(s.closed&&s.pending.length)throw Error("pending after close");
    for(const i of Array.from({length:N},(_,i)=>i)){
      const l=s.loc[i], b=s.buffer.filter(x=>x===i).length, p=s.pending.filter(x=>x===i).length, d=s.delivered.filter(x=>x===i).length, a=s.admitted.filter(x=>x===i).length;
      if(!["fresh","pending","buffer","delivered","rejected"].includes(l)||b!==Number(l==="buffer")||p!==Number(l==="pending")||d!==Number(l==="delivered")||a!==Number(l==="buffer"||l==="delivered"))throw Error("payload conservation");
      if((l==="pending")!==(s.ticket[i]==="claimed"))throw Error("ticket claim");
      if(l==="fresh"&&!["issued","pre_cancelled"].includes(s.ticket[i]))throw Error("fresh ticket");
      if(l!=="fresh"&&l!=="pending"&&!["settled","cancelled"].includes(s.ticket[i]))throw Error("terminal ticket");
    }
    if(JSON.stringify(s.admitted)!==JSON.stringify([...s.delivered,...s.buffer]))throw Error("FIFO delivery");
  };
  const reject=(s,i,cancel=false)=>{s.loc[i]=mutation==="drop-rejection"?"lost":"rejected";s.ticket[i]=cancel?"cancelled":"settled";};
  const admit=(s,i)=>{s.loc[i]="buffer";s.ticket[i]="settled";s.buffer.push(i);s.admitted.push(i);};
  const next=s=>{
    const out=[];
    const add=(name,fn)=>{const t=clone(s);fn(t);out.push([name,t]);};
    for(let i=0;i<N;i++){
      if(s.loc[i]==="fresh"){
        if(s.ticket[i]==="issued")add("cancel-before "+i,t=>{t.ticket[i]="pre_cancelled";});
        for(const async of [false,true])add((async?"async ":"try ")+i,t=>{
          if(t.closed||t.ticket[i]==="pre_cancelled"){reject(t,i,t.ticket[i]==="pre_cancelled"&&!t.closed);return;}
          if(t.buffer.length<capacity&&!t.pending.length){admit(t,i);return;}
          if(async&&t.pending.length<budget){t.pending.push(i);t.loc[i]="pending";t.ticket[i]="claimed";return;}
          reject(t,i);
        });
      }
      if(s.loc[i]==="pending")add("cancel-pending "+i,t=>{t.pending=t.pending.filter(x=>x!==i);reject(t,i,true);});
      if(mutation==="revoke-admitted"&&s.loc[i]==="buffer")add("late cancel "+i,t=>{t.buffer=t.buffer.filter(x=>x!==i);reject(t,i,true);});
    }
    if(s.buffer.length)add("pop",t=>{
      const i=t.buffer.shift();t.loc[i]="delivered";t.delivered.push(i);
      if(!t.closed&&t.pending.length){
        const expected=t.pending[0];
        const selected=mutation==="lifo-pending"?t.pending.pop():t.pending.shift();
        if(selected!==expected)throw Error("FIFO pending admission");
        admit(t,selected);
      }
    });
    if(!s.closed)add("close",t=>{t.closed=true;for(const i of t.pending)reject(t,i);t.pending=[];});
    return out;
  };
  const seen=new Set([key(initial)]), work=[[initial,[]]];let edges=0;
  for(let p=0;p<work.length;p++){
    const [s,path]=work[p];
    try{check(s);for(const [label,t] of next(s)){edges++;try{check(t);}catch(e){return {counterexample:[...path,label],error:String(e.message)};}const k=key(t);if(!seen.has(k)){seen.add(k);work.push([t,[...path,label]]);}}}
    catch(e){return {counterexample:path,error:String(e.message)};}
  }
  return {states:seen.size,edges};
}
const baseline = verifyBoundedQueue();
if (baseline.states !== 439 || baseline.edges !== 1458) throw Error(JSON.stringify(baseline));
console.log('baseline', JSON.stringify(baseline));
for (const mutation of ['drop-rejection','revoke-admitted','lifo-pending']) {
 const result = verifyBoundedQueue(mutation);
 if (!result.counterexample) throw Error('undetected mutation: '+mutation);
 console.log(mutation, JSON.stringify(result));
}
