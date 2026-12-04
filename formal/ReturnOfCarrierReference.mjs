// Finite reference only: three alias/callable nodes, five result shapes.
// Not a proof of Java parser/typechecker correspondence or generic specialization.
function verifyReturnOfReference(){
 const outcomes=["int","bool","Task<int>","Task<bool>","Task<Option<int>>"];
 const alphabet=[...outcomes.map(result=>({kind:"callable",result})),{kind:"scalar"},{kind:"ambiguous"},...Array.from({length:3},(_,target)=>({kind:"alias",target}))];
 function candidate(graph,root,mutation="none",seen=new Set()){
   if(seen.has(root))return mutation==="cycle"?"int":"reject:cycle";
   seen.add(root);const n=graph[root];
   if(n.kind==="alias")return candidate(graph,n.target,mutation,seen);
   if(n.kind==="ambiguous")return mutation==="ambiguous"?"int":"reject:ambiguous";
   if(n.kind==="scalar")return mutation==="scalar"?"int":"reject:noncallable";
   if(mutation==="unwrap"&&n.result.startsWith("Task<"))return n.result.slice(5,-1);
   if(mutation==="erase"&&n.result.startsWith("Task<"))return "Task<int>";
   return n.result;
 }
 function oracle(graph,root){
   let current=root;const walked=[];
   for(let step=0;step<=graph.length;step++){
     if(walked.includes(current))return "reject:cycle";
     walked.push(current);const node=graph[current];
     switch(node.kind){
       case "callable":return node.result;
       case "ambiguous":return "reject:ambiguous";
       case "scalar":return "reject:noncallable";
       case "alias":current=node.target;break;
       default:throw new Error("unknown reference node");
     }
   }
   throw new Error("oracle traversal escaped finite graph");
 }
 const mutants=["cycle","ambiguous","scalar","unwrap","erase"];const detected=Object.fromEntries(mutants.map(m=>[m,0]));const reached=new Set();let graphs=0,queries=0;
 for(const a of alphabet)for(const b of alphabet)for(const c of alphabet){const graph=[a,b,c];graphs++;for(let root=0;root<3;root++){const expected=oracle(graph,root);reached.add(expected);if(candidate(graph,root)!==expected)throw new Error("reference mismatch "+JSON.stringify({graph,root,expected}));for(const m of mutants)if(candidate(graph,root,m)!==expected)detected[m]++;queries++;}}
 if(reached.size!==8||Object.values(detected).some(n=>n===0))throw new Error("vacuous reference");
 return {graphs,queries,outcomes:reached.size,mutants:detected};
}
console.log('RETURN_OF_REFERENCE_PASS '+JSON.stringify(verifyReturnOfReference()));
