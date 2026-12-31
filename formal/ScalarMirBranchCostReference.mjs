// Finite reference only: two terminal-branch callers over one straight-line leaf.
// Compares compositional costs against explicit independent path enumeration.
// No frontend/runtime correspondence or physical resource proof.
function verifyBranchCosts(){
 const regions=[[],["op"],["call"],["call","call"]];
 let checked=0, paths=0, mutants={sumArms:0,omitBranch:0,collapseCalls:0,omitDepth:0};
 const leaf={pre:["op"],yes:[],no:[],branch:false};
 function summary(f,callee,mutation=""){
   function region(r){let w=r.length,d=1,seen=false;for(const i of r)if(i==="call"){if(mutation!=="collapseCalls"||!seen)w+=callee.w;seen=true;d=Math.max(d,mutation==="omitDepth"?callee.d:1+callee.d)}return {w,d}}
   const p=region(f.pre);if(!f.branch)return {w:1+p.w,d:p.d};
   const a=region(f.yes),b=region(f.no);
   return {w:1+p.w+(mutation==="omitBranch"?0:1)+(mutation==="sumArms"?a.w+b.w:Math.max(a.w,b.w)),d:Math.max(p.d,a.d,b.d)}
 }
 function traces(f,callee){
   function region(r){let states=[{w:0,d:1}];for(const i of r){const options=i==="call"?callee.map(c=>({w:1+c.w,d:1+c.d})):[{w:1,d:1}];states=states.flatMap(s=>options.map(o=>({w:s.w+o.w,d:Math.max(s.d,o.d)})))}return states}
   const arms=f.branch?[...region(f.yes),...region(f.no)]:[{w:0,d:1}];
   return region(f.pre).flatMap(p=>arms.map(a=>({w:1+p.w+(f.branch?1:0)+a.w,d:Math.max(p.d,a.d)})))
 }
 const config=[];for(const pre of regions)for(const yes of regions)for(const no of regions)config.push({pre,yes,no,branch:true});
 const L=summary(leaf,null),T=traces(leaf,null);
 for(const a of config)for(const b of config){const s=summary(b,summary(a,L));const t=traces(b,traces(a,T));paths+=t.length;const o={w:Math.max(...t.map(x=>x.w)),d:Math.max(...t.map(x=>x.d))};if(s.w!==o.w||s.d!==o.d)throw Error("oracle mismatch");for(const m of Object.keys(mutants)){const v=summary(b,summary(a,L,m),m);if(v.w!==o.w||v.d!==o.d)mutants[m]++}checked++}
 for(const [m,n] of Object.entries(mutants))if(!n)throw Error("surviving mutant "+m);
 return {checked,paths,mutants};
}
console.log(JSON.stringify(verifyBranchCosts()));
