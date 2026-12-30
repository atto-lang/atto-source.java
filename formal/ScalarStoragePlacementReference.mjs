// Abstract finite placement reference; not production compiler analysis.
function placementReference(){
 // Finite acyclic diamond. All candidate values are defined before the split.
 // Block order: entry, left, right, join. A suspension is after each block's uses.
 // Live-across is a MAY property, not an assertion that every path suspends.
 const successors=[[1,2],[3],[3],[]],paths=[[0,1,3],[0,2,3]];
 // Escape means outliving the lexical frame in the same actor, never cross-actor mail.
 const kinds=["scalar","fixed_owned","dynamic_owned","loan"];
 let cases=0,spills=0,denied=0;const mutants={ignoreRight:0,ignoreJoin:0,spillDead:0,loanAcross:0,offsetEscape:0};
 function classify(k,live,escape){
   if(k==="loan")return live||escape?"reject":"scoped_loan";
   if(escape||k==="dynamic_owned")return "actor_heap";
   if(live)return "continuation";
   return k==="scalar"?"ssa":"stack_candidate";
 }
 for(let use=0;use<16;use++)for(let suspend=0;suspend<16;suspend++){
   const before=[false,false,false,false],after=[false,false,false,false];
   for(let i=3;i>=0;i--){after[i]=successors[i].some(j=>before[j]);before[i]=!!(use&(1<<i))||after[i]}
   const actual=after.some((v,i)=>v&&!!(suspend&(1<<i)));
   let expected=false,left=false,noJoin=false;
   for(const [pi,path] of paths.entries())for(let i=0;i<path.length;i++)if(suspend&(1<<path[i]))for(let j=i+1;j<path.length;j++)if(use&(1<<path[j])){expected=true;if(pi===0)left=true;if(path[j]!==3)noJoin=true}
   if(actual!==expected)throw Error("liveness mismatch");
   for(const kind of kinds)for(const escape of [false,true]){
     const got=classify(kind,actual,escape);
     const oracle=kind==="loan"?(escape||expected?"reject":"scoped_loan"):kind==="dynamic_owned"||escape?"actor_heap":expected?"continuation":kind==="scalar"?"ssa":"stack_candidate";
     if(got!==oracle)throw Error("placement mismatch");
     if(got==="continuation")spills++;if(got==="reject")denied++;
     if(classify(kind,left,escape)!==got)mutants.ignoreRight++;
     if(classify(kind,noJoin,escape)!==got)mutants.ignoreJoin++;
     if(classify(kind,!!suspend,escape)!==got)mutants.spillDead++;
     if(kind==="loan"&&actual&&!escape&&got!=="scoped_loan")mutants.loanAcross++;
     if(kind==="fixed_owned"&&escape&&classify(kind,actual,false)!==got)mutants.offsetEscape++;
     cases++;
   }
 }
 for(const [k,n] of Object.entries(mutants))if(!n)throw Error("surviving "+k);
 return {cases,spills,denied,mutants};
}
console.log(JSON.stringify(placementReference()));
