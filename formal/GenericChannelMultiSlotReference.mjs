// Bounded independent reference for direct generic Channel width admission.
// Not a proof of TypeChecker refinement, unknown-type provenance, or runtime safety.
function verify() {
  "use strict";
  // Width symbols represent known numeric source spellings, not erased types.
  // 0 is an unknown argument witness; explicit -1 is a nonnumeric annotation.
  const options = [0,-1,1,2,3];
  const alphabet = [];
  for(let slot=0;slot<2;slot++) for(let width=0;width<=3;width++) alphabet.push([slot,width]);
  function scan(args, explicit, mutant="") {
    const inferred = [0,0];
    for(let i=0;i<args.length;i++) {
      let [slot,width]=args[i];
      if(mutant==="ignoreLast" && i===args.length-1) continue;
      if(mutant==="ignoreFirst" && i===0) continue;
      if(mutant==="mergeSlots") slot=0;
      if(width===0) { if(mutant==="resetUnknown") inferred[slot]=0; continue; }
      const declared=mutant==="ignoreExplicit"?0:explicit[slot];
      if(declared===-1) continue;
      const expected=declared||inferred[slot];
      if(expected!==0 && expected!==width) return false;
      if(declared===0 && inferred[slot]===0) inferred[slot]=width;
    }
    return true;
  }
  function oracle(args, explicit) {
    return [0,1].every(slot=>{
      if(explicit[slot]===-1) return true;
      const observed = new Set(args.filter(([s,w])=>s===slot&&w!==0).map(([,w])=>w));
      if(explicit[slot]!==0) observed.add(explicit[slot]);
      return observed.size<=1;
    });
  }
  const mutants={ignoreLast:0,ignoreFirst:0,mergeSlots:0,resetUnknown:0,ignoreExplicit:0};
  let cases=0,accepted=0,rejected=0,reverseChecks=0;
  function walk(args) {
    for(const a of options) for(const b of options) {
      const exp=[a,b], expected=oracle(args,exp), actual=scan(args,exp);
      if(actual!==expected) throw Error("oracle mismatch");
      if(scan([...args].reverse(),exp)!==expected) throw Error("order mismatch");
      cases++;reverseChecks++; if(actual) accepted++; else rejected++;
      for(const m of Object.keys(mutants)) if(scan(args,exp,m)!==expected) mutants[m]++;
    }
    if(args.length<4) for(const entry of alphabet) walk([...args,entry]);
  }
  walk([]);
  if(cases!==117025 || accepted+rejected!==cases || Object.values(mutants).some(n=>n===0)) throw Error("coverage or mutation failure");
  return {cases,accepted,rejected,reverseChecks,mutants};
}
console.log(JSON.stringify(verify()));
