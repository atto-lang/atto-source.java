// Run with: node verification/actor-local-cell-model-565.js
// Exhaustive only for this finite abstraction: two actor domains, two carriers,
// one slot, two usable generations, and empty/full payload. No concurrency,
// weak count, destructor, graph traversal, or compiler implementation proof.
function verifyActorLocalCellModel() {
  // Finite abstract design model, not a Java runtime or a proof of its implementation.
  // Explicit retirement models a future non-GC allocation domain, not Java WeakReference GC.
  const actors = [0, 1], carriers = [0, 1], generations = [1, 2];
  const initial = { phase: "empty", owner: -1, gen: 0, value: false };
  const key = s => JSON.stringify(s);
  const check = (b, m) => { if (!b) throw new Error(m); };
  function step(s, a) {
    if (a.op === "allocate") {
      if (s.phase === "live" || s.gen === 2) return [s, false];
      return [{phase:"live",owner:a.actor,gen:s.gen+1,value:true},true];
    }
    if (s.phase !== "live" || a.actor !== s.owner ||
        a.domain !== s.owner || a.gen !== s.gen) return [s,false];
    if (a.op === "clear") return [{...s,value:false},true];
    if (a.op === "set") return [{...s,value:true},true];
    if (a.op === "retire") return [{...s,phase:"retired",value:false},true];
    if (a.op === "upgrade") return [s,true];
    throw new Error("unknown op");
  }
  const actions = [];
  for (const actor of actors) for (const carrier of carriers) {
    actions.push({op:"allocate",actor,carrier});
    for (const domain of actors) for (const gen of generations)
      for (const op of ["clear","set","retire","upgrade"])
        actions.push({op,actor,carrier,domain,gen});
  }
  const queue = [initial], seen = new Set([key(initial)]);
  let transitions=0, accepted=0, rejected=0, upgrades=0, emptyUpgrades=0;
  let crossDomainRejects=0, staleRejects=0, exhaustedRejects=0, migrations=0;
  for (let i=0; i<queue.length; i++) {
    const s=queue[i];
    for (const a of actions) {
      const [next, ok] = step(s,a);
      transitions++;
      if (ok) accepted++; else rejected++;
      const [other, otherOk] = step(s,{...a,carrier:1-a.carrier});
      check(otherOk===ok && key(other)===key(next),"carrier changed logical authority");
      migrations++;
      check(next.gen>=s.gen && next.gen<=2,"generation monotonicity");
      if (!ok) check(key(next)===key(s),"rejection mutated state");
      if (a.op==="allocate") {
        check(ok===(s.phase!=="live" && s.gen<2),"allocation admission");
        if (ok) check(next.phase==="live" && next.owner===a.actor && next.gen===s.gen+1,"fresh identity");
        if (s.phase!=="live" && s.gen===2) { check(!ok,"generation wrap"); exhaustedRejects++; }
      } else {
        const authorized=s.phase==="live" && a.actor===s.owner && a.domain===s.owner && a.gen===s.gen;
        check(ok===authorized,"operation admitted without live matching identity");
        if (s.phase==="live" && (a.actor!==s.owner || a.domain!==s.owner)) {check(!ok,"domain separation");crossDomainRejects++;}
        if (s.phase==="live" && a.gen!==s.gen) {check(!ok,"stale handle");staleRejects++;}
        check(next.gen===s.gen && next.owner===s.owner,"nonallocation changed identity");
        if (a.op==="upgrade") {
          check(key(next)===key(s),"upgrade changed abstract state");
          if (ok) {upgrades++; if (!s.value) emptyUpgrades++;}
        }
        if (ok && a.op==="retire") check(next.phase==="retired" && !next.value,"retirement");
        if (ok && a.op==="clear") check(next.phase==="live" && !next.value,"clear must not retire");
        if (ok && a.op==="set") check(next.phase==="live" && next.value,"set must retain identity");
      }
      if (!seen.has(key(next))) {seen.add(key(next));queue.push(next);}
    }
  }
  check(upgrades>0 && emptyUpgrades>0 && crossDomainRejects>0 && staleRejects>0 && exhaustedRejects>0,"vacuous coverage");
  return {states:seen.size,transitions,accepted,rejected,upgrades,emptyUpgrades,crossDomainRejects,staleRejects,exhaustedRejects,migrations};
}
console.log(JSON.stringify(verifyActorLocalCellModel(), null, 2));
