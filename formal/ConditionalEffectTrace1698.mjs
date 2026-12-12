// Bounded conditional effect-trace reference, following atto-spec #290 and
// atto-source.java #1698/#2027. Run with: node formal/ConditionalEffectTrace1698.mjs
// This checks a finite abstract model, NOT compiler refinement, real guest
// execution, actual defer semantics, exceptions, ownership or native AOT.
// Both arms are statically admitted before any evaluation; 'fault' is an
// abstract divergent outcome, not a specified source-level exception API.
function verify(){
  const forms=["value-if","ternary","braced-ternary","prefix-do-if","suffix-if-do","braced-if"];
  const arms=["int","bool","fault","missing"];
  const mutants=["double-predicate","eager-other","wrong-return-scope","skip-dead-type","drop-cleanup","reverse-cleanup"];
  // Abstract source admission: every present normal result must be i32.
  // 'fault' is a statically valid diverging arm. Missing else is admitted only
  // for the imperative forms. No claim about parsing, error ABI or real cleanup.
  function run(form,p,left,right,mutant="none"){
    const value=forms.indexOf(form)<3;
    const a=p===true?left:right,b=p===true?right:left;
    const good=x=>x==="int"||x==="fault";
    if(typeof p!=="boolean"||left==="missing"||(value&&right==="missing"))return "reject";
    if(mutant==="skip-dead-type"?!(good(a)||(!value&&a==="missing")):!good(left)||!(good(right)||(!value&&right==="missing")))return "reject";
    const trace=["predicate"];
    if(mutant==="double-predicate")trace.push("predicate");
    const chosen=p?"then":"else",other=p?"else":"then";
    if(mutant==="eager-other"&&b!=="missing")trace.push("enter:"+other);
    if(a==="missing")return trace.concat("continue").join("|");
    trace.push("enter:"+chosen);
    if(a==="fault")trace.push("fault");
    else trace.push("result:7");
    if(mutant!=="drop-cleanup"){
      if(mutant==="reverse-cleanup")trace.push("cleanup:outer","cleanup:inner");
      else trace.push("cleanup:inner","cleanup:outer");
    }
    if(a==="fault")trace.push("propagate");
    else trace.push((mutant==="wrong-return-scope"?!value:value)?"join:7":"exit:7");
    if(a!=="fault"&&(mutant==="wrong-return-scope"?!value:value))trace.push("continue");
    return trace.join("|");
  }
  // Relational oracle uses literal trace outcomes and a separate admission table.
  function expected(form,p,l,r){
    const v=["value-if","ternary","braced-ternary"].includes(form);
    if(![true,false].includes(p)||!["int","fault"].includes(l))return "reject";
    if(!["int","fault",...(v?[]:["missing"])].includes(r))return "reject";
    const outcomes={
      "then/int":v?"predicate|enter:then|result:7|cleanup:inner|cleanup:outer|join:7|continue":"predicate|enter:then|result:7|cleanup:inner|cleanup:outer|exit:7",
      "else/int":v?"predicate|enter:else|result:7|cleanup:inner|cleanup:outer|join:7|continue":"predicate|enter:else|result:7|cleanup:inner|cleanup:outer|exit:7",
      "then/fault":"predicate|enter:then|fault|cleanup:inner|cleanup:outer|propagate",
      "else/fault":"predicate|enter:else|fault|cleanup:inner|cleanup:outer|propagate",
      "else/missing":"predicate|continue"
    };
    return outcomes[p?"then/"+l:"else/"+r];
  }
  let total=0,accepted=0;const detected=Object.fromEntries(mutants.map(m=>[m,0]));
  for(const f of forms)for(const p of [true,false,0])for(const l of arms)for(const r of arms){
    total++;const want=expected(f,p,l,r);
    if(want!=="reject")accepted++;
    if(run(f,p,l,r)!==want)throw Error("reference mismatch "+JSON.stringify([f,p,l,r,want]));
    for(const m of mutants)if(run(f,p,l,r,m)!==want)detected[m]++;
  }
  if(Object.values(detected).some(n=>n===0))throw Error("undetected mutant");
  return {total,accepted,rejected:total-accepted,detected};
}
console.log("CONDITIONAL_EFFECT_TRACE_REFERENCE "+JSON.stringify(verify()));
