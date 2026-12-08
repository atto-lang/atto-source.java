// Bounded reference only: no Java FFM or concurrency correspondence.
import assert from 'node:assert/strict';
const N = 3;
// task/arena phases: absent, live, retiring, retired.
// receipts: 0 absent, 1 physical + accounting, 2 accounting-only.
const initial = { tasks: Array(N).fill(0), arenas: Array(N).fill(0), pins: Array(N*N).fill(0) };
const ix = (t,a) => t*N+a;
function invariant(s) {
  for (let t=0;t<N;t++) for (let a=0;a<N;a++) {
    const p=s.pins[ix(t,a)], T=s.tasks[t], A=s.arenas[a];
    assert.ok(p===0 || p===1 || p===2);
    if (T===1 && (A===1 || A===2)) assert.equal(p,1);
    if (T===0 || T===3 || A===0 || A===3) assert.equal(p,0);
    if (p===2) assert.equal(T,2);
  }
}
function* next(s) {
  const edit=(label,fn)=>{const v=structuredClone(s);fn(v);return [label,v];};
  for(let t=0;t<N;t++) {
    if(s.tasks[t]===0 && !s.arenas.some(a=>a>=2)) yield edit('task admission',v=>{
      v.tasks[t]=1;for(let a=0;a<N;a++) if(v.arenas[a]===1)v.pins[ix(t,a)]=1;
    });
    if(s.tasks[t]===1)yield edit('task retirement',v=>{v.tasks[t]=2;});
    if(s.tasks[t]===2) {
      for(let a=0;a<N;a++) {
        const i=ix(t,a);
        if(s.pins[i]===1) {
          yield edit('physical failure',()=>{});
          yield edit('physical success',v=>{v.pins[i]=2;});
        }
        if(s.pins[i]===2) {
          yield edit('accounting failure',()=>{});
          yield edit('accounting success',v=>{v.pins[i]=0;});
        }
      }
      if(s.pins.slice(t*N,(t+1)*N).every(p=>p===0))yield edit('task retired',v=>{v.tasks[t]=3;});
    }
  }
  for(let a=0;a<N;a++) {
    if(s.arenas[a]===0 && !s.tasks.includes(2))yield edit('arena admission',v=>{
      v.arenas[a]=1;for(let t=0;t<N;t++)if(v.tasks[t]===1)v.pins[ix(t,a)]=1;
    });
    if(s.arenas[a]===1)yield edit('arena retirement',v=>{v.arenas[a]=2;});
    if(s.arenas[a]===2 && s.tasks.every((_,t)=>s.pins[ix(t,a)]===0))yield edit('arena retired',v=>{v.arenas[a]=3;});
  }
}
const key=s=>JSON.stringify(s), seen=new Set([key(initial)]), queue=[initial];
const edges={};let controls=0;
const witnessed=new Set();
for(let q=0;q<queue.length;q++) {
  const s=queue[q];invariant(s);
  for(const [label,v] of next(s)) {
    invariant(v);edges[label]=(edges[label]??0)+1;
    if(label.endsWith('failure'))assert.deepEqual(v,s);
    if(label==='accounting success') {
      const changed=s.pins.findIndex((p,i)=>p!==v.pins[i]);
      assert.equal(s.pins[changed],2);assert.equal(v.pins[changed],0);
    }
    if(!seen.has(key(v))){seen.add(key(v));queue.push(v);}
  }
  // Negative controls are deliberately invalid abstract transitions, not runtime exploits.
  for(let t=0;t<N;t++)for(let a=0;a<N;a++) {
    const p=s.pins[ix(t,a)];
    if(p===1&&s.tasks[t]===1&&!witnessed.has('missing live pin')) {
      const v=structuredClone(s);v.pins[ix(t,a)]=0;assert.throws(()=>invariant(v));witnessed.add('missing live pin');controls++;
    }
    if(p===2&&!witnessed.has('premature task retirement')) {
      const v=structuredClone(s);v.tasks[t]=3;assert.throws(()=>invariant(v));witnessed.add('premature task retirement');controls++;
    }
    if(p===2&&s.arenas[a]===2&&!witnessed.has('premature arena retirement')) {
      const v=structuredClone(s);v.arenas[a]=3;assert.throws(()=>invariant(v));witnessed.add('premature arena retirement');controls++;
    }
  }
}
assert.equal(controls,3);
assert.ok(edges['physical failure']>0 && edges['accounting failure']>0);
assert.ok(queue.some(s=>s.tasks.every(t=>t===3)&&s.arenas.every(a=>a===3)));
console.log(JSON.stringify({states:seen.size,edges:Object.values(edges).reduce((a,b)=>a+b,0),physicalFailures:edges['physical failure'],accountingFailures:edges['accounting failure'],accountingCompletions:edges['accounting success'],negativeControls:controls,invariantViolations:0}));
