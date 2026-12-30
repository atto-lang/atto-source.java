// Bounded specification model, not a proof of ActorRuntime or JVM implementation.
// Run: node ci/formal/actor-allocation-budget-model.mjs
// Two actors; actor budget 3; runtime budget 4; unit transitions; no concurrency refinement.
function verify() {
  // Two actors, one runtime-owned pool; unit charges, finite bounds.
  const actorCap = 3, globalCap = 4;
  const key = s => JSON.stringify(s);
  const total = s => s.a.reduce((sum,x)=>sum+x.h+x.m, s.shared);
  const invariant = s => s.shared >= 0 && total(s)<=globalCap &&
    s.a.every(x=>x.h>=0 && x.m>=0 && x.h+x.m<=actorCap &&
      (x.live || (x.h===0 && x.m===0)));
  const initial = {a:[{live:true,h:0,m:0},{live:true,h:0,m:0}],shared:0};
  const queue=[initial], seen=new Set([key(initial)]);
  let transitions=0,rejected=0,retirements=0;
  const check=(b,msg)=>{if(!b)throw Error(msg)};
  const clone=s=>JSON.parse(key(s));
  for(let i=0;i<queue.length;i++){
    const s=queue[i];
    check(invariant(s),"reachable invariant");
    const ops=[];
    for(let a=0;a<2;a++) {
      for(const field of ["h","m"]) {
        for(const delta of [-1,1])ops.push({a,field,delta});
      }
      ops.push({a,field:"retire",delta:0});
    }
    for(const delta of [-1,1])ops.push({a:-1,field:"shared",delta});
    for(const op of ops){
      const n=clone(s), x=op.a<0?null:n.a[op.a];
      let ok=false;
      if(op.a<0) {
        ok=op.delta<0?s.shared>0:total(s)<globalCap;
        if(ok)n.shared+=op.delta;
      } else if(op.field==="retire") {
        ok=x.live;
        if(ok){x.live=false;x.h=0;x.m=0;retirements++;}
      } else {
        ok=x.live && (op.delta<0?x[op.field]>0:
          x.h+x.m<actorCap && total(s)<globalCap);
        if(ok)x[op.field]+=op.delta;
      }
      transitions++;
      if(!ok){rejected++;check(key(n)===key(s),"rejection mutated state");}
      check(invariant(n),"transition invariant");
      if(op.a>=0){
        check(key(n.a[1-op.a])===key(s.a[1-op.a]),"peer state changed");
        check(n.shared===s.shared,"actor operation changed shared pool");
      } else check(key(n.a)===key(s.a),"shared operation changed actor state");
      const k=key(n);
      if(!seen.has(k)){seen.add(k);queue.push(n);}
    }
  }
  // Negative controls: independent predicates must reject impossible states.
  const invalid=[
    {a:[{live:true,h:2,m:2},{live:true,h:0,m:0}],shared:0},
    {a:[{live:true,h:2,m:1},{live:true,h:1,m:0}],shared:1},
    {a:[{live:false,h:1,m:0},{live:true,h:0,m:0}],shared:0},
    {a:[{live:true,h:-1,m:0},{live:true,h:0,m:0}],shared:0}
  ];
  for(const s of invalid)check(!invariant(s),"negative control accepted");
  return {states:seen.size,transitions,rejected,retirements,negativeControls:invalid.length};
}
console.log(JSON.stringify(verify()));
