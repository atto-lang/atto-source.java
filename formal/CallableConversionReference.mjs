// Closed abstract signature equality and identity conversion reference.
// No parser, actual Java type resolution, closure allocation, or runtime refinement claim.
const kinds=["int","bool","string"], signatures=[[]];
for(let n=1;n<=3;n++)for(const p of signatures.filter(x=>x.length===n-1))for(const t of kinds)signatures.push([...p,t]);
const sigs=signatures.flatMap(params=>kinds.map(result=>({params,result})));
let cases=0,admitted=0,evals=0;
const mutants={arity:0,param:0,result:0,effect:0,duplicateEval:0};
const same=(a,b)=>a.length===b.length&&a.every((v,i)=>v===b[i]);
// mask represents independently mismatching effect/async/mutability metadata.
for(const a of sigs)for(const b of sigs)for(const mask of [0,1,2,3,4,5,6,7]){
 const expected=JSON.stringify(a)===JSON.stringify(b)&&mask===0;
 const actual=same(a.params,b.params)&&a.result===b.result&&mask===0;
 if(expected!==actual)throw Error("disagreement");
 cases++;
 if(actual){
  admitted++;
  let n=0;const operand=()=>{n++;return a};const value=operand();
  if(n!==1||value!==a)throw Error("evaluation");evals++;
  if((()=>{let c=0;const op=()=>{c++;return a};op();op();return c})()!==1)mutants.duplicateEval++;
 }
 if((a.params.slice(0,Math.min(a.params.length,b.params.length)).every((v,i)=>v===b.params[i])&&a.result===b.result&&mask===0)!==expected)mutants.arity++;
 if((a.params.length===b.params.length&&a.result===b.result&&mask===0)!==expected)mutants.param++;
 if((same(a.params,b.params)&&mask===0)!==expected)mutants.result++;
 if((same(a.params,b.params)&&a.result===b.result)!==expected)mutants.effect++;
}
if(Object.values(mutants).some(v=>v===0))throw Error("mutation");
const receipt={signatures:sigs.length,cases,admitted,rejected:cases-admitted,evals,mutants};
const expected={signatures:120,cases:115200,admitted:120,rejected:115080,evals:120,mutants:{arity:612,param:2340,result:240,effect:840,duplicateEval:120}};
if(JSON.stringify(receipt)!==JSON.stringify(expected))throw Error("inventory mismatch");
console.log(JSON.stringify(receipt));
