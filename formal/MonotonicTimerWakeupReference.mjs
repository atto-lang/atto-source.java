// Finite, single park-round reference of MonotonicTimerDriver's wakeup handshake.
// Atomic wheel scan/publication under lock; insertion under same lock; volatile
// publication read; one retained LockSupport permit. Not a Java memory-model proof.
import assert from 'node:assert/strict';
const initial = (base) => ({stage:0, wake:base, pub:-1, mask:0, p:[0,0], permit:0});
const minimum = (s, base, delays) => Math.min(base,...delays.filter((_,i)=>s.mask&(1<<i)));
function explore(base,delays,mode='correct') {
  const q=[{s:initial(base),path:[]}], seen=new Set([JSON.stringify(q[0].s)]);
  let edges=0, terminals=0, missed=0, witness=null; const events=new Set();
  for(let k=0;k<q.length;k++) {
    const {s,path}=q[k]; const push=(label,mut)=>{
      const t=structuredClone(s); mut(t); edges++; events.add(label);
      const key=JSON.stringify(t); if(!seen.has(key)){seen.add(key);q.push({s:t,path:[...path,label]});}
    };
    if(s.stage===3 && s.p.every(x=>x===3) && minimum(s,base,delays)<s.wake){missed++;witness??=path;}
    if(s.p.every(x=>x===3)&&(s.stage===3||s.stage===4)) terminals++;
    if(s.stage===0) push('scan', t=>{t.wake=minimum(s,base,delays);if(mode==='split-publication')t.stage=1;else{t.pub=t.wake;t.stage=2;}});
    if(s.stage===1) push('publish-stale-scan',t=>{t.pub=t.wake;t.stage=2;});
    if(s.stage===2) push(s.permit?'park-consumes-permit':'park-blocks',t=>{t.stage=s.permit?4:3;t.permit=0;});
    for(let i=0;i<2;i++) {
      if(s.p[i]===0) push(`arm${i}`,t=>{t.mask|=1<<i;t.p[i]=1;});
      if(s.p[i]===1) push(`check${i}`,t=>{t.p[i]=mode!=='no-unpark'&&delays[i]<s.pub?2:3;});
      if(s.p[i]===2) push(s.stage===3?`unpark-blocked${i}`:`unpark-before-park${i}`,t=>{
        t.p[i]=3;
        if(s.stage===3){t.stage=4;t.permit=0;}
        else if(mode!=='drop-permit')t.permit=1;
      });
    }
  }
  return {states:seen.size,edges,terminals,missed,witness,events:[...events].sort()};
}
let total={states:0,edges:0,terminals:0}; const cases=[];
for (const base of [9,100]) for(const d0 of [2,9,12]) for(const d1 of [5,9,12]) {
 const r=explore(base,[d0,d1]); assert.equal(r.missed,0); assert(r.terminals>0);
 for(const key of Object.keys(total)) total[key]+=r[key];
 cases.push({base,delays:[d0,d1],states:r.states,edges:r.edges});
}
const live=explore(9,[2,5]);
assert(live.events.includes('park-consumes-permit'));
assert(live.events.some(x=>x.startsWith('unpark-blocked')));
for(const mode of ['split-publication','drop-permit','no-unpark']) {
 const r=explore(9,[2,5],mode); assert(r.missed>0,mode); assert(r.witness);
 console.log(`MUTATION ${mode}: missed=${r.missed} witness=${r.witness.join(' -> ')}`);
}
console.log(`PASS configurations=${cases.length} states=${total.states} transitions=${total.edges} terminal_states=${total.terminals} missed_earlier_deadline=0`);
console.log('Scope: one finite driver park round, two producers, serialized wheel mutation and publication, no elapsed-time/deadline firing, JVM memory-order or fairness proof.');
