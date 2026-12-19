// Portable finite reference for Atto spec #34 and Java #1709.
// No compiler execution, refinement, or native qualification claim.
function verify(){
  // Finite abstraction of direct bare call admission, not full dispatch.
  const domain={direct:[false,true],actor:[false,true],name:["ordinary","builtin","handle_state"],frame:["free","static","constructor","instance"],ownerMatches:[false,true],self:[false,true],local:["none","callable","noncallable"],family:["none","wrongArity","privateDenied","admitted"],dynamicFamily:[false,true],root:["none","wrongArity","admitted"],imported:[false,true]};
  const keys=Object.keys(domain);
  const mutants=["arityFallback","localBypass","forgedFrame","dynamicLookup","sealedFallback","builtinHijack","privateFallback","rootFallback"];
  function classify(s,m=""){
    if(!s.direct)return "outside";
    const owner=s.frame==="instance"&&s.ownerMatches&&s.self;
    if(s.actor&&s.frame==="instance"&&s.name==="handle_state"&&m!=="sealedFallback")return "sealed-deny";
    if(s.name==="builtin"&&m!=="builtinHijack")return "builtin";
    if(s.local!=="none"&&m!=="localBypass")return s.local==="callable"?"local":"deny-local";
    const methodOwner=owner||(m==="forgedFrame"&&s.self);
    const family=s.family!=="none"||(m==="dynamicLookup"&&s.dynamicFamily);
    if(methodOwner&&family){
      if(s.family==="admitted"||s.family==="none")return "method";
      if(s.family==="wrongArity"&&m!=="arityFallback")return "deny-arity";
      if(s.family==="privateDenied"&&m!=="privateFallback")return "deny-private";
    }
    if(s.root==="admitted")return "root";
    if(s.root==="wrongArity"&&m!=="rootFallback")return "deny-root-arity";
    return s.imported?"import":"unresolved";
  }
  // Declarative ordered namespace partition, independent of mutant code.
  function contract(s){
    const eligible=s.frame==="instance"&&s.ownerMatches&&s.self;
    const sealed=s.direct&&s.actor&&s.frame==="instance"&&s.name==="handle_state";
    const local=s.local!=="none";
    const rules=[
      [!s.direct,"outside"],[sealed,"sealed-deny"],[s.name==="builtin","builtin"],
      [local,s.local==="callable"?"local":"deny-local"],
      [eligible&&s.family!=="none",({admitted:"method",wrongArity:"deny-arity",privateDenied:"deny-private"})[s.family]],
      [s.root!=="none",s.root==="admitted"?"root":"deny-root-arity"],
      [true,s.imported?"import":"unresolved"]
    ];
    return rules.find(([enabled])=>enabled)[1];
  }
  let cases=0;const outcomes={},detected=Object.fromEntries(mutants.map(m=>[m,0]));
  function walk(i,s){
    if(i<keys.length){for(const v of domain[keys[i]])walk(i+1,{...s,[keys[i]]:v});return;}
    cases++;const expected=contract(s);const got=classify(s);
    if(expected!==got)throw Error(JSON.stringify({s,expected,got}));
    outcomes[got]=(outcomes[got]||0)+1;
    if(classify({...s,dynamicFamily:!s.dynamicFamily})!==got)throw Error("dynamic family changed lexical selection");
    for(const m of mutants)if(expected!==classify(s,m))detected[m]++;
  }
  walk(0,{});
  if(cases!==27648||Object.keys(outcomes).length!==12||Object.values(detected).some(n=>n===0))throw Error(JSON.stringify({cases,outcomes,detected}));
  return {cases,outcomes,detected};
}
console.log(JSON.stringify(verify()));
