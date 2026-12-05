// Finite reference contract for strict numeric Channel<T> provenance.
// Scope: one abstract channel, one alias, one buffered value, scalar widths.
// A known handle witness must be preserved across every alias/transfer;
// unknown evidence must never become an exact numeric read witness.
// This is NOT a refinement proof of TypeChecker, Channel, or any backend.
const widths = ['i32','i64','int','f32','f64','float'];
const UNKNOWN = '?';
const erase = w => ['i32','i64','int'].includes(w) ? 'integer' :
  ['f32','f64','float'].includes(w) ? 'floating' : '?';
const sameErasure = (a,b) => erase(a) === erase(b);
const require = (ok,msg) => { if (!ok) throw new Error(msg); };
function explore(mutation='none') {
  const seen = new Set(), queue = [];
  const reach = new Set();
  let edges = 0, violations = 0, first = null;
  const key = s => JSON.stringify(s);
  function admit(s, trace) {
    const k = key(s);
    if (!seen.has(k)) { seen.add(k); queue.push({s,trace}); }
  }
  for (const owner of widths) admit({owner,alias:null,buffer:null},['new Channel<'+owner+'>']);
  function bad(trace) { violations++; if (!first) first=trace; }
  for (let i=0;i<queue.length;i++) {
    const {s,trace} = queue[i];
    function step(label, next) { edges++; admit(next,[...trace,label]); }
    // An opaque transfer may forget evidence but must not invent it.
    // Treat assignment, parameter passing and returned-handle adoption alike.
    for (const target of [...widths,UNKNOWN]) {
      for (const witness of [s.owner,s.alias].filter(x=>x!==null)) {
        const allowed = target===UNKNOWN || target===witness ||
          (mutation==='erased-alias' && witness!==UNKNOWN && sameErasure(target,witness)) ||
          (mutation==='retype-unknown' && witness===UNKNOWN && target!==UNKNOWN);
        if (allowed) step('transfer '+witness+' -> '+target,{...s,alias:target});
      }
    }
    const handles = [['original',s.owner],['alias',s.alias]].filter(([,w])=>w!==null);
    for (const [label,witness] of handles) {
      if (s.buffer===null) {
        for (const value of widths) {
          const allowed = witness===value ||
            (mutation==='erased-write' && witness!==UNKNOWN && sameErasure(witness,value));
          if (allowed) {
            if (value===s.owner) reach.add('matching-write');
            step(label+' write '+value,{...s,buffer:value});
          } else if (witness!==UNKNOWN && witness!==value && sameErasure(witness,value)) {
            reach.add('cross-width-write-rejected');
          }
        }
      } else {
        for (const annotation of [null,...widths]) {
          // A typed read cannot assert a witness that was not established by
          // the channel. Unknown may be consumed without a typed result.
          let result = witness;
          if (annotation!==null && annotation!==witness) {
            if (mutation==='erased-annotation' && witness!==UNKNOWN && sameErasure(annotation,witness)) result=annotation;
            else if (mutation==='annotation-from-unknown' && witness===UNKNOWN) result=annotation;
            else { if(witness!==UNKNOWN && sameErasure(annotation,witness)) reach.add('cross-width-annotation-rejected'); continue; }
          }
          const t=[...trace,label+' select '+(annotation??'inferred')+' -> '+result];
          if (result!==UNKNOWN && (result!==s.buffer || result!==s.owner)) bad(t);
          if (result===s.buffer && result===s.owner) reach.add(annotation===null?'matching-inferred-read':'matching-annotated-read');
          if (result===UNKNOWN) reach.add('unknown-read-no-width');
          step(t.at(-1),{...s,buffer:null});
        }
      }
    }
  }
  return {mutation,states:seen.size,edges,violations,reach:[...reach].sort(),counterexample:first};
}
const reference=explore();
require(reference.violations===0,'reference allowed numeric laundering');
for (const name of ['matching-write','matching-inferred-read','matching-annotated-read','unknown-read-no-width','cross-width-write-rejected','cross-width-annotation-rejected']) require(reference.reach.includes(name),'missing reachability '+name);
console.log(JSON.stringify(reference));
for (const mutation of ['erased-alias','erased-write','erased-annotation','annotation-from-unknown','retype-unknown']) {
  const result=explore(mutation);
  require(result.violations>0 && result.counterexample!==null,'undetected mutant '+mutation);
  console.log(JSON.stringify(result));
}
console.log('ATTO_CHANNEL_NUMERIC_PROVENANCE_REFERENCE_PASS');
