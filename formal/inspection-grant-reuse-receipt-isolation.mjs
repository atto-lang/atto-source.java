// Finite abstract reference: two grants, two physical slots, two facade epochs, two generations per grant.
// Atomic operations, trusted receipt fields. No implementation refinement or unbounded theorem.
function checkGrantReuseReceiptIsolation() {
  const G=2,C=2,E=2,K=2;
  const init=()=>({epoch:1,open:true,next:[0,0],owner:[-1,-1],slots:[null,null],debt:0});
  const key=JSON.stringify;
  const copy=s=>({ ...s,next:[...s.next],owner:[...s.owner],slots:s.slots.map(x=>x&&({...x}))});
  const charged=x=>x&&x.phase!==4;
  const live=x=>x&&(x.phase===1||x.phase===2);
  const actions=[{op:"close"},{op:"reopen"}];
  for(let g=0;g<G;g++)for(let s=0;s<C;s++)actions.push({op:"admit",g,s});
  for(let s=0;s<C;s++)for(let rs=0;rs<C;rs++)for(let g=0;g<G;g++)for(let k=1;k<=K;k++)for(let e=1;e<=E;e++)for(const op of ["start","revoke","retire"])actions.push({op,s,rs,g,k,e});
  function auth(s,a){const x=s.slots[a.s];return !!(s.open&&x&&a.rs===a.s&&a.e===s.epoch&&a.g===x.g&&a.k===x.k);}
  function step(s,a,m){
    const n=copy(s),x=s.slots[a.s];
    if(a.op==="close"){if(!s.open||s.debt!==0)return null;n.open=false;return n;}
    if(a.op==="reopen"){if(s.open||s.epoch===E)return null;return {...init(),epoch:s.epoch+1};}
    if(a.op==="admit"){
      if(!s.open||s.owner[a.g]!==-1||charged(x)||s.next[a.g]===K||s.debt===C)return null;
      const k=++n.next[a.g];n.slots[a.s]={g:a.g,k,phase:1};n.owner[a.g]=a.s;n.debt++;return n;
    }
    if(!s.open||!x||(a.rs!==a.s&&m!=="wrong-slot")||(a.e!==s.epoch&&m!=="stale-facade")||a.g!==x.g||(a.k!==x.k&&m!=="stale-generation"))return null;
    if(a.op==="start"&&x.phase===1)n.slots[a.s].phase=2;
    else if(a.op==="revoke"&&x.phase===1){n.slots[a.s].phase=3;n.owner[x.g]=-1;if(m==="early-credit")n.debt--;}
    else if(a.op==="retire"&&(charged(x)||(m==="duplicate-retire"&&x.phase===4))){
      n.slots[a.s].phase=4;n.debt--;
      if(live(x)||m==="stale-release")n.owner[x.g]=-1;
    }else return null;
    return n;
  }
  function invariant(s){
    if(s.debt!==s.slots.filter(charged).length||s.debt<0||s.debt>C||(!s.open&&s.debt!==0))return "physical conservation";
    for(let g=0;g<G;g++){
      const owned=s.slots.map((x,i)=>live(x)&&x.g===g?i:-1).filter(i=>i!==-1);
      if(owned.length>1||s.owner[g]!==(owned[0]??-1))return "grant identity";
      const ids=s.slots.filter(x=>charged(x)&&x.g===g).map(x=>x.k);
      if(new Set(ids).size!==ids.length||ids.some(k=>k<1||k>s.next[g]))return "request generation";
    }
    return null;
  }
  function explore(m){
    const q=[[init(),[]]],seen=new Set([key(init())]);let accepted=0,denied=0;
    const covers={oldDebtNewGrant:false,fullDebt:false,replaced:false,reusedSlot:false,retiredDuplicateDenied:false,staleEpochDenied:false,staleGenerationDenied:false,wrongSlotDenied:false};
    for(let i=0;i<q.length;i++){
      const [s,trace]=q[i],error=invariant(s);
      if(error)return {error,trace,states:seen.size,accepted,denied};
      covers.oldDebtNewGrant ||= s.slots.some(x=>x?.phase===3&&s.owner[x.g]!==-1);
      covers.fullDebt ||= s.debt===C;
      covers.replaced ||= s.epoch===2&&s.open;
      covers.reusedSlot ||= s.slots.some(x=>live(x)&&x.k===2);
      for(const a of actions){
        const n=step(s,a,m);
        if(!n){
          denied++;
          if(a.op==="retire"){
            const x=s.slots[a.s];
            if(x&&a.rs===a.s&&a.g===x.g&&a.k===x.k&&a.e===s.epoch&&x.phase===4&&s.open)covers.retiredDuplicateDenied=true;
            if(x&&charged(x)&&s.open&&a.rs===a.s&&a.g===x.g&&a.k===x.k&&a.e<s.epoch)covers.staleEpochDenied=true;
            if(x&&charged(x)&&s.open&&a.rs===a.s&&a.g===x.g&&a.k<x.k&&a.e===s.epoch)covers.staleGenerationDenied=true;
            if(x&&charged(x)&&s.open&&a.rs!==a.s&&a.g===x.g&&a.k===x.k&&a.e===s.epoch)covers.wrongSlotDenied=true;
          }
          continue;
        }
        accepted++;
        if(["start","revoke","retire"].includes(a.op)&&!auth(s,a))return {error:"unauthenticated callback changed state",trace:[...trace,a],states:seen.size,accepted,denied};
        const h=key(n);if(!seen.has(h)){seen.add(h);q.push([n,[...trace,a]]);}
      }
    }
    return {states:seen.size,accepted,denied,covers};
  }
  const baseline=explore("");
  if(baseline.error||!Object.values(baseline.covers).every(Boolean))throw Error(JSON.stringify(baseline));
  const mutants=Object.fromEntries(["wrong-slot","stale-facade","stale-generation","early-credit","duplicate-retire","stale-release"].map(m=>[m,explore(m)]));
  if(!Object.values(mutants).every(m=>m.error&&m.trace.length))throw Error(JSON.stringify(mutants));
  return {baseline,mutants};
}
console.log(JSON.stringify(checkGrantReuseReceiptIsolation()));
