// Abstract historical #509 static-declaration policy, not a parser implementation proof.
// Declaration namespace blocks were historical syntax; current main uses file-scope metadata.
// This reference does not ratify historical syntax or constrain local structural types.
function check(mutation="none"){
 const kinds=["alias","interface","class","abstract-class","function","actor","binding","module","namespace"];
 let checked=0,accepted=0,rejected=0,witness=null;
 for(const container of ["module","namespace"])for(const context of ["static","runtime"])for(const kind of kinds)for(const phase of ["parse","expand","shake","abi"]){
  const expected=context==="static"&&(container==="module"||kinds.indexOf(kind)<4);
  const actual=(context==="static"||mutation==="runtime-declaration")&&(container==="module"||kinds.indexOf(kind)<4||mutation==="widen-namespace");
  const outKind=mutation==="erase-kind"&&phase!=="parse"?"module":container;
  checked++;
  if(actual)accepted++;else rejected++;
  if(actual!==expected||(expected&&outKind!==container)){if(!witness)witness={container,context,kind,phase,expected,actual,outKind};}
 }
 return {checked,accepted,rejected,witness};
}
const a=check(), mutants=["runtime-declaration","widen-namespace","erase-kind"].map(check);
if(a.witness||mutants.some(x=>!x.witness))throw Error("policy mismatch");
console.log(JSON.stringify({a,mutants}));
console.log("STATIC_DECLARATION_REFERENCE_ONLY_PASS checks=144 mutants=3");
