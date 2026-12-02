// Bounded abstract state-loan safety model; not runtime refinement.
// Two participants, two restarts, capped abstract write counter.
// STOP is modeled as a terminal quiescence barrier, not the initial STOP request.
// This model makes no fairness, progress, native memory or real-runtime claim.
// Reproduce: node formal/namespace-actor-loan-fence-model.mjs
function check(){
 const bound=2;
 const initial={generation:0,phase:"live",readers:[-1,-1],writer:-1,used:0};
 const acts=["r0","r1","w0","w1","drop0","drop1","stop","restart","read0","read1","write0","write1","stale0","stale1"];
 const terminal=s=>s.phase==="stopped";
 function step(s,a,mut){
  const n={...s,readers:[...s.readers]};const i=Number(a.at(-1));
  if(a==="stop"){if(terminal(s))return null;n.phase="stopped";if(mut!=="stop-retains"){n.readers=[-1,-1];n.writer=-1;}return {n,access:false};}
  if(a==="restart"){if(!terminal(s)||s.generation===bound)return null;n.phase="live";n.generation++;return {n,access:false};}
  if(a.startsWith("stale")){if(!s.generation||terminal(s))return null;return {n,access:mut==="stale-authority"};}
  if(terminal(s))return null;
  if(a==="r0"||a==="r1"){if(s.readers[i]!==-1||s.writer!==-1)return null;n.readers[i]=s.generation;return {n,access:false};}
  if(a==="w0"||a==="w1"){if(s.writer!==-1|| (mut!=="reader-writer-overlap"&&s.readers.some(x=>x!==-1)))return null;n.writer=i;return {n,access:false};}
  if(a.startsWith("drop")){if(n.writer===i)n.writer=-1;else if(n.readers[i]!==-1)n.readers[i]=-1;else return null;return {n,access:false};}
  if(a.startsWith("read")){return {n,access:s.readers[i]===s.generation||s.writer===i};}
  if(a.startsWith("write")){const access=s.writer===i||(mut==="read-can-write"&&s.readers[i]===s.generation);if(access&&n.used<bound)n.used++;return {n,access};}
  return null;
 }
 function invariant(s,a,r){
  const n=r.n,i=Number(a.at(-1));
  if(n.writer!==-1&&n.readers.some(x=>x!==-1))return "writer overlaps reader";
  if(terminal(n)&&(n.writer!==-1||n.readers.some(x=>x!==-1)))return "STOP retained loan";
  if(n.readers.some(x=>x!==-1&&x!==n.generation))return "stale reader";
  if(a.startsWith("stale")&&r.access)return "old generation accepted";
  if(a.startsWith("write")&&r.access&&s.writer!==i)return "write without exclusive loan";
  if(n.used!==s.used&&(!a.startsWith("write")||!r.access))return "unauthorized state mutation";
  if(a.startsWith("read")&&r.access&&s.writer!==i&&s.readers[i]!==s.generation)return "read without loan";
  return null;
 }
 function explore(mut){const queue=[{s:initial,trace:[]}],seen=new Set([JSON.stringify(initial)]);let edges=0;for(let j=0;j<queue.length;j++){const {s,trace}=queue[j];for(const a of acts){const r=step(s,a,mut);if(!r)continue;edges++;const v=invariant(s,a,r),t=[...trace,a];if(v)return {states:seen.size,edges,violation:v,witness:t};const key=JSON.stringify(r.n);if(!seen.has(key)){seen.add(key);queue.push({s:r.n,trace:t});}}}return {states:seen.size,edges,violation:null};}
 const reference=explore("none");if(reference.violation)throw Error(JSON.stringify(reference));const mutants={};for(const m of ["reader-writer-overlap","stop-retains","stale-authority","read-can-write"]){const r=explore(m);if(!r.violation)throw Error("missed "+m);mutants[m]=r;}return {reference,mutants};
}
console.log(JSON.stringify(check(),null,2));
