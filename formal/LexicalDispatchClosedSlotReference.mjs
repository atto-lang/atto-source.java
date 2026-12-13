// Bounded abstract successor to LexicalDispatchFamilyReference.mjs (#2511; sampled #1709).
// One queried name; arities 0..2, two callable kinds, independent lexical and dynamic slot masks.
// Dynamic instance slots represent possible overrides, not arbitrary valid class hierarchies.
// Visibility, effects, ownership, generic contracts, actual guest refinement and backend execution are out of scope.
function verifyClosedSlots(){
 const slots=Array.from({length:6},(_,i)=>({kind:i<3?"instance":"static",arity:i%3}));
 const members=mask=>slots.filter((_,i)=>(mask&(1<<i))!==0);
 const count={cases:0,mutants:{dynamicAdmission:0,staticFamily:0,wrongArityFallback:0,wrongKindOverride:0,wrongArityOverride:0,ignoreOverride:0}};
 function resolve(lex,dyn,arity,authority,mutant=""){
   const family=lex.filter(s=>s.kind==="instance"||mutant==="staticFamily");
   if(!authority||(!family.length&&!(mutant==="dynamicAdmission"&&dyn.some(s=>s.kind==="instance"))))return "outer";
   const selected=family.find(s=>s.arity===arity);
   if(!selected&&!(mutant==="dynamicAdmission"&&dyn.some(s=>s.kind==="instance"&&s.arity===arity)))return mutant==="wrongArityFallback"?"outer":"reject_arity";
   const override=dyn.some(s=>(s.kind==="instance"||mutant==="wrongKindOverride")&&(s.arity===arity||mutant==="wrongArityOverride"));
   return override&&mutant!=="ignoreOverride"?"override":"lexical";
 }
 for(let l=0;l<64;l++)for(let d=0;d<64;d++)for(let arity=0;arity<3;arity++)for(const authority of [false,true]){
   const bit=1<<arity;
   // Independent oracle uses a bitset; only the lexical instance mask chooses the family.
   const expected=!authority||!(l&7)?"outer":!(l&bit)?"reject_arity":(d&bit)?"override":"lexical";
   const lex=members(l),dyn=members(d);
   if(resolve(lex,dyn,arity,authority)!==expected)throw Error("slot mismatch");
   if(resolve([...lex].reverse(),[...dyn].reverse(),arity,authority)!==expected)throw Error("order dependence");
   count.cases++;
   for(const m of Object.keys(count.mutants))if(resolve(lex,dyn,arity,authority,m)!==expected)count.mutants[m]++;
 }
 if(count.cases!==24576||Object.values(count.mutants).some(n=>n===0))throw Error("vacuous reference "+JSON.stringify(count));
 return count;
}
console.log(JSON.stringify(verifyClosedSlots()));
