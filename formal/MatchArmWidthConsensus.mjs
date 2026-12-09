// Abstract new fixed-scalar certificate only; no parser, compiler or runtime refinement.
// Literal-only and direct tagged-payload legacy admission remain separate.
function verifyWidthConsensus(){
  // Each row models a checked arm outcome, not a parser or runtime.
  const arms=[
    {id:"int-literal",width:"int",kind:"literal"},
    {id:"float-literal",width:"float",kind:"literal"},
    {id:"const-int-local",width:"int",kind:"fixed",local:true,scalar:true},
    {id:"val-int-local",width:"int",kind:"fixed",local:true,scalar:true},
    {id:"const-i8-local",width:"i8",kind:"fixed",local:true,scalar:true},
    {id:"val-float-local",width:"float",kind:"fixed",local:true,scalar:true},
    {id:"let-int-local",width:"int",kind:"rebindable",local:true,scalar:true},
    {id:"outer-int",width:"int",kind:"fixed",local:false,scalar:true},
    {id:"unproven-local",width:null,kind:"fixed",local:true,scalar:true},
    {id:"aggregate-local",width:"int",kind:"fixed",local:true,scalar:false},
    {id:"erased-result",width:null,kind:"unknown"},
    {id:"pattern-int",width:"int",kind:"pattern"}
  ];
  const annotations=[null,"int","i8","float"];
  const mutants=["ignoreUnknown","admitLet","firstWidth","trustAnnotation","outerLocal","aggregate","noLocal"];
  const witnesses=Object.fromEntries(mutants.map(m=>[m,0]));
  function stepModel(list,annotation,mutant=null){
    let common=null,hasLocal=false,valid=true;
    for(const a of list){
      let width=null;
      if(a.kind==="literal")width=a.width;
      else if((a.kind==="fixed"||(mutant==="admitLet"&&a.kind==="rebindable"))
        &&(a.local||mutant==="outerLocal")&&(a.scalar||mutant==="aggregate")&&a.width!==null){
        hasLocal=true;width=a.width;
      }
      if(width===null){if(mutant!=="ignoreUnknown")valid=false;}
      else if(common===null)common=width;
      else if(common!==width&&mutant!=="firstWidth")valid=false;
    }
    if(mutant==="trustAnnotation"&&annotation!==null&&hasLocal)return annotation;
    return valid&&(hasLocal||mutant==="noLocal")&&common!==null&&(annotation===null||annotation===common)?common:null;
  }
  function specification(list,annotation){
    const fixed=new Set(["const-int-local","val-int-local","const-i8-local","val-float-local"]);
    const accepted=new Set(["int-literal","float-literal",...fixed]);
    if(!list.some(a=>fixed.has(a.id))||!list.every(a=>accepted.has(a.id)))return null;
    const widths=new Set(list.map(a=>a.width));
    if(widths.size!==1)return null;
    const [width]=widths;
    return annotation===null||annotation===width?width:null;
  }
  let cases=0,certified=0,denied=0;
  function visit(list){
    if(list.length){
      for(const annotation of annotations){
        const want=specification(list,annotation);
        const got=stepModel(list,annotation);
        if(got!==want)throw Error("width consensus mismatch");
        if(stepModel([...list].reverse(),annotation)!==want)throw Error("order dependence");
        cases++;if(got===null)denied++;else certified++;
        for(const m of mutants)if(stepModel(list,annotation,m)!==want)witnesses[m]++;
      }
    }
    if(list.length<4)for(const arm of arms)visit([...list,arm]);
  }
  visit([]);
  if(!certified||Object.values(witnesses).some(n=>n===0))throw Error("vacuous reference");
  return {cases,certified,denied,reverseOrderChecks:cases,mutants:witnesses};
}
console.log(JSON.stringify(verifyWidthConsensus()));
