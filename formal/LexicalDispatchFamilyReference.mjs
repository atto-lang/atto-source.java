// Bounded abstract name-resolution policy, not a compiler implementation or refinement proof.
// One queried name, local presence/callability, reserved builtin, lexical instance authority,
// lexical family/arity membership, root/import candidates, and dynamic subclass shape.
// Root/import priority is a model assumption; ambiguity, access and effects are out of scope.
function verify() {
  const result = {cases:0, mutants:{arityFallback:0,dynamicHijack:0,nonInstanceSelf:0,ignoreLocal:0,ignoreReserved:0}};
  const options = [false,true];
  // The model has one candidate name; arity membership implies a lexical family.
  function resolve(x, mutant="") {
    if (x.local && mutant!=="ignoreLocal") return x.localCallable?"local":"reject_local";
    if (x.reserved && mutant!=="ignoreReserved") return "builtin";
    const authority=x.instance||mutant==="nonInstanceSelf";
    const family=x.family||(mutant==="dynamicHijack"&&x.dynamic);
    if (authority&&family) {
      if (x.exact||(mutant==="dynamicHijack"&&x.dynamic)) return "method";
      if (mutant!=="arityFallback") return "reject_arity";
    }
    return x.root?"root":x.imported?"import":"unresolved";
  }
  // An independently specified partition; dynamic receiver shape is deliberately absent.
  function expected(x) {
    const rules=[
      [x.local && !x.localCallable,"reject_local"],
      [x.local && x.localCallable,"local"],
      [!x.local && x.reserved,"builtin"],
      [!x.local&&!x.reserved&&x.instance&&x.family&&x.exact,"method"],
      [!x.local&&!x.reserved&&x.instance&&x.family&&!x.exact,"reject_arity"],
      [!x.local&&!x.reserved&&(!x.instance||!x.family)&&x.root,"root"],
      [!x.local&&!x.reserved&&(!x.instance||!x.family)&&!x.root&&x.imported,"import"],
      [!x.local&&!x.reserved&&(!x.instance||!x.family)&&!x.root&&!x.imported,"unresolved"]
    ].filter(([match])=>match);
    if(rules.length!==1) throw Error("oracle partition "+JSON.stringify(x));
    return rules[0][1];
  }
  for(const local of options)for(const localCallable of options)for(const reserved of options)
  for(const instance of options)for(const family of options)for(const exact of options)
  for(const root of options)for(const imported of options)for(const dynamic of options) {
    if(exact&&!family || localCallable&&!local)continue;
    const x={local,localCallable,reserved,instance,family,exact,root,imported,dynamic};
    const y=expected(x);
    if(resolve(x)!==y||resolve({...x,dynamic:!dynamic})!==y)throw Error("reference mismatch "+JSON.stringify(x));
    result.cases++;
    for(const m of Object.keys(result.mutants))if(resolve(x,m)!==y)result.mutants[m]++;
  }
  if(result.cases!==288||Object.values(result.mutants).some(n=>n===0))throw Error(JSON.stringify(result));
  return result;
}
console.log(JSON.stringify(verify()));
