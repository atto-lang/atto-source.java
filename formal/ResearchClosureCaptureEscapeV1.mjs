// Research draft: Explore closure escape checks across critical scopes
// Scala capture checking; extends existing ProjectedOwnership and typed capture work with a small nested-closure escape oracle. Assumes trusted finite capture graph.
// Host-only finite oracle; NOT guest/compiler/runtime evidence or a general proof.
// Run: node formal/ResearchClosureCaptureEscapeV1.mjs
(function suite(){
 const check=(v,m)=>{if(!v)throw Error(m)};
 function closureCaps(root,g){const seen=new Set(),caps=new Set(),todo=[root];while(todo.length){const id=todo.pop();if(seen.has(id))continue;seen.add(id);const n=g[id];if(!n){caps.add("unknown");continue;}for(const c of n.caps)caps.add(c);todo.push(...n.closures);}return caps;}
 const canEscape=c=>![...c].some(x=>x==="critical"||x==="actor_mut"||x==="unknown");
 const g={outer:{caps:[],closures:["inner"]},inner:{caps:["critical"],closures:["outer"]},pure:{caps:["immutable"],closures:[]},bad:{caps:[],closures:["missing"]}};
 check(!canEscape(closureCaps("outer",g)),"nested critical capture");check(canEscape(closureCaps("pure",g)),"immutable closure");check(!canEscape(closureCaps("bad",g)),"unresolved closure");check(closureCaps("outer",g).size===1,"cycle converges");
})();
console.log("host model assertions passed");
