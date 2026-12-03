// Abstract optimistic import-cache publication. Not a proof of IncrementalCompiler.
// Two workers, each with one immutable candidate, plus an external reader.
// Version never wraps in this bounded model. A stale or invalid candidate must not publish.
function verify() {
  const faults = ["ignoreEpoch", "splitPublish", "rejectPublishes", "skipEpoch"];
  const hits = Object.fromEntries(faults.map(f => [f, 0]));
  const equal = (a, b) => JSON.stringify(a) === JSON.stringify(b);
  let histories = 0, events = 0, commits = 0, stale = 0, invalid = 0, reads = 0;
  function initial() { return { epoch: 0, helper: 0, importer: 0, tx: [null, null] }; }
  function apply(old, event, candidates, fault = "") {
    const s = JSON.parse(JSON.stringify(old));
    const [kind, worker] = event;
    if (kind === "read") return { s, receipt: [s.epoch, s.helper, s.importer] };
    if (kind === "begin") {
      s.tx[worker] = { epoch: s.epoch, candidate: candidates[worker] };
      return { s, receipt: "begun" };
    }
    const t = s.tx[worker];
    s.tx[worker] = null;
    if (!t.candidate.valid) {
      if (fault === "rejectPublishes") s.helper = t.candidate.abi;
      return { s, receipt: "invalid" };
    }
    if (t.epoch !== s.epoch && fault !== "ignoreEpoch") return { s, receipt: "stale" };
    s.helper = t.candidate.abi;
    if (fault !== "splitPublish") s.importer = t.candidate.abi;
    if (fault !== "skipEpoch") s.epoch++;
    return { s, receipt: "committed" };
  }
  // Independent event-log oracle: published snapshots are derived from successful commits,
  // and captured versions from the number of prior successful commits.
  function oracle(history, candidates) {
    const log = [], captured = [null, null];
    let receipt = null;
    for (const [kind, w] of history) {
      if (kind === "begin") { captured[w] = log.length; receipt = "begun"; }
      else if (kind === "read") { const abi = log.at(-1) ?? 0; receipt = [log.length, abi, abi]; }
      else {
        if (!candidates[w].valid) receipt = "invalid";
        else if (captured[w] !== log.length) receipt = "stale";
        else { log.push(candidates[w].abi); receipt = "committed"; }
        captured[w] = null;
      }
    }
    const abi = log.at(-1) ?? 0;
    return { s: { epoch: log.length, helper: abi, importer: abi, tx: captured.map((v,w)=>v===null?null:{epoch:v,candidate:candidates[w]}) }, receipt };
  }
  const candidates = [0,1].flatMap(abi=>[false,true].map(valid=>({abi,valid})));
  for (const a of candidates) for (const b of candidates) {
    const pair = [a,b];
    // All legal interleavings of two begin/commit pairs and one independent reader.
    function walk(history, progress, readDone, actual, mutants) {
      if (history.length === 5) { histories++; return; }
      const enabled = [];
      for(let w=0;w<2;w++) if(progress[w]<2) enabled.push([progress[w]===0?"begin":"commit",w]);
      if(!readDone) enabled.push(["read",0]);
      for(const event of enabled) {
        const nextHistory = [...history,event];
        const expected = oracle(nextHistory,pair);
        const result = apply(actual,event,pair);
        if(!equal(result,expected)) throw Error("refinement mismatch");
        if(result.s.helper!==result.s.importer) throw Error("partial visibility");
        if(event[0]==="commit" && result.receipt!=="committed" &&
           !equal([actual.epoch,actual.helper,actual.importer],[result.s.epoch,result.s.helper,result.s.importer])) throw Error("rejection mutated cache");
        events++;
        if(result.receipt==="committed") commits++;
        if(result.receipt==="stale") stale++;
        if(result.receipt==="invalid") invalid++;
        if(event[0]==="read") reads++;
        const nextMutants = {};
        for(const f of faults) {
          const m = apply(mutants[f],event,pair,f);
          if(!equal(m,expected)) hits[f]++;
          nextMutants[f]=m.s;
        }
        const nextProgress=progress.slice();
        if(event[0]!=="read") nextProgress[event[1]]++;
        walk(nextHistory,nextProgress,readDone||event[0]==="read",result.s,nextMutants);
      }
    }
    walk([], [0,0], false, initial(), Object.fromEntries(faults.map(f=>[f,initial()])));
  }
  if(histories!==480 || !commits || !stale || !invalid || !reads || Object.values(hits).some(n=>n===0)) throw Error("incomplete coverage");
  return {histories,events,commits,stale,invalid,reads,mutants:hits};
}
console.log(JSON.stringify(verify()));
