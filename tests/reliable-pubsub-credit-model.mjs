// Abstract two-delivery credit/ref conservation model for ActorEventBus.
// Not a proof that the Java future/channel implements atomic handoff.
// One subscription shares the credit counter across concurrent deliveries.
import assert from 'node:assert/strict';
const clone = x => structuredClone(x);
function explore(mode) {
  const candidate = mode === "candidate";
  const initial = {credit: 2, ds: Array.from({length:2}, () => ({phase:'reserved', ref:0, released:false, handed:false}))};
  const seen = new Set(), queue = [{s:initial, trace:[]}];
  let transitions = 0, violation = null;
  function release(s, i) {
    const d = s.ds[i];
    if (candidate && d.released) return;
    // Existing aggregate release clamps at zero, masking a duplicate release.
    s.credit = Math.max(0, s.credit - 1);
    d.ref--;
    d.released = true;
  }
  for (let cursor=0; cursor<queue.length; cursor++) {
    const {s, trace} = queue[cursor];
    const k = JSON.stringify(s);
    if (seen.has(k)) continue;
    seen.add(k);
    const expected = s.ds.filter(d => d.phase !== 'retired').length;
    const refOk = s.ds.every(d => d.ref === (['retained','pending','buffered','report-failed'].includes(d.phase) ? 1 : 0));
    if (s.credit !== expected || !refOk) { violation ??= {trace,s,expected}; continue; }
    for (let i=0;i<2;i++) {
      const d=s.ds[i];
      function step(label, fn) {
        const n=clone(s); fn(n,n.ds[i]); transitions++;
        if (!seen.has(JSON.stringify(n))) queue.push({s:n,trace:[...trace,`${i}:${label}`]});
      }
      switch (d.phase) {
        case 'reserved':
          step('retain',(_,x)=>{x.phase='retained';x.ref=1;});
          step('abort before retain',(n,x)=>{n.credit--;x.phase='retired';x.released=true;});
          break;
        case 'retained':
          step('pre-handoff abort',(n,x)=>{release(n,i);x.phase='retired';});
          step('pending handoff',(_,x)=>{x.phase='pending';x.handed=true;});
          step('buffered handoff',(_,x)=>{x.phase='buffered';x.handed=true;});
          break;
        case 'pending':
          step('channel cancellation',(n,x)=>{release(n,i);x.phase='retired';});
          step('channel settles success',(_,x)=>{x.phase='buffered';x.handed=true;});
          break;
        case 'buffered':
          step('consume/drain',(n,x)=>{release(n,i);x.phase='retired';});
          step('registration/reporting throws after handoff',(n,x)=>{
            if (mode === "early-release") release(n,i);
            x.phase='report-failed';
          });
          break;
        case 'report-failed':
          step('consume/drain after failed report',(n,x)=>{release(n,i);x.phase='retired';});
          break;
        case 'retired':
          // Only retained deliveries can have a late/duplicate callback.
          if (d.released && d.handed) step('duplicate cleanup notification',(n)=>{
            if (mode === "duplicate-release") { if (n.credit > 0) n.credit--; }
            else if (candidate) release(n,i);
          });
          break;
      }
    }
  }
  return {mode,states:seen.size,transitions,violation};
}
const early=explore("early-release"), duplicate=explore("duplicate-release"), candidate=explore("candidate");
assert.ok(early.violation,'early release must expose a counterexample');
assert.ok(duplicate.violation,'duplicate release must expose a counterexample');
assert.equal(candidate.violation,null,'candidate must conserve credits and references');
assert.ok(candidate.states>10 && candidate.transitions>10,'nonvacuity');
console.log(JSON.stringify({early,duplicate,candidate},null,2));
