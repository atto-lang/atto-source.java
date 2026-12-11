// Research draft: Explore closure escape checks across critical scopes
// Scala capture checking; extends existing ProjectedOwnership and typed capture work with a small nested-closure escape oracle. Assumes trusted finite capture graph.
// Host-only finite oracle; NOT guest/compiler/runtime evidence or a general proof.
// Run: node formal/ResearchClosureCaptureEscapeV1.mjs
// Wave 2: stronger finite model and regression assertions; not guest evidence.
(function suite(){
 const check=(x,m)=>{if(!x)throw Error(m)};
 function caps(root,g){const seen=new Set(),out=new Set(),todo=[root];while(todo.length){const id=todo.pop();if(seen.has(id))continue;seen.add(id);if(!g.has(id)){out.add("unknown");continue;}const n=g.get(id);for(const c of n.caps)out.add(c);todo.push(...n.closures);}return out;}
 const canEscape=s=>[...s].every(x=>x==="immutable");
 let tested=0;for(let graph=0;graph<512;graph++)for(let cap=0;cap<8;cap++){const g=new Map();for(let i=0;i<3;i++){const closures=[];for(let j=0;j<3;j++)if(graph&(1<<(i*3+j)))closures.push(j);g.set(i,{caps:[cap&(1<<i)?"critical":"immutable"],closures});}
 // Independent transitive closure via Floyd-Warshall.
 const reach=Array.from({length:3},(_,i)=>Array.from({length:3},(_,j)=>i===j||g.get(i).closures.includes(j)));
 for(let k=0;k<3;k++)for(let i=0;i<3;i++)for(let j=0;j<3;j++)reach[i][j] ||= reach[i][k]&&reach[k][j];
 for(let i=0;i<3;i++){const expected=!reach[i].some((r,j)=>r&&!!(cap&(1<<j)));check(canEscape(caps(i,g))===expected,"escape vs independent closure");tested++;}}
 check(tested===12288,"coverage");check(!canEscape(caps("missing",new Map())),"unknown closure");check(!canEscape(new Set(["future_effect"])),"unknown capability kind");
})();
console.log("host model assertions passed");
