import assert from 'node:assert/strict';

// Abstract single cleanup-aware task, at most one resumed guest turn.
// Logical phase, physical carrier lease and accepted wrapper are distinct.
// Not a Java memory-model proof or a proof of cleanup/notification liveness.
const initial = { phase: 'NEW', executing: false, accepted: 0,
  entered: false, resumed: false, winner: 'none', liveAtDeadline: false,
  timerClassified: false, quarantine: false, retired: false };
const key = s => JSON.stringify(s);
function successors(s, mode) {
  const result = [];
  const add = (name, change) => result.push([name, {...s, ...change}]);
  if (s.phase === 'NEW') add('reserve initial wrapper', {phase:'QUEUED', accepted:1});
  if (s.phase === 'QUEUED' && !s.executing && s.accepted)
    add('enter carrier', {executing:true});
  if (s.phase === 'QUEUED' && s.executing)
    add('claim RUNNING', {phase:'RUNNING', entered:true});
  if (s.phase === 'RUNNING') {
    add('normal completion', {phase:'TERMINAL', winner:'normal'});
    if (!s.resumed) add('suspend lexical continuation', {phase:'WAITING'});
  }
  if (s.executing && (s.phase === 'WAITING' || s.phase === 'TERMINAL'))
    add('carrier fully exits', {executing:false});
  if (!s.executing && s.accepted && (s.phase === 'WAITING' || s.phase === 'TERMINAL'))
    add('release accepted wrapper', {accepted:0});
  if (s.phase === 'WAITING' && !s.executing && !s.accepted && !s.resumed)
    add('reserve resumed wrapper', {phase:'QUEUED', accepted:1, resumed:true});
  if (s.phase !== 'TERMINAL') {
    const live = s.phase === 'RUNNING' || s.phase === 'WAITING' ||
      (s.phase === 'QUEUED' && s.resumed);
    const classified = mode !== 'split';
    const quarantine = classified && live && !(mode === 'omit-waiting' && s.phase === 'WAITING');
    add('deadline wins terminal CAS', {phase:'TERMINAL', winner:'deadline',
      liveAtDeadline:live, timerClassified:classified, quarantine});
  }
  if (s.winner === 'deadline' && !s.timerClassified)
    add('late quarantine latch', {timerClassified:true, quarantine:s.liveAtDeadline});
  if (s.phase === 'TERMINAL' && !s.executing &&
      (!s.accepted || mode === 'omit-wrapper') && !s.quarantine && !s.retired)
    add('claim clean retirement', {retired:true});
  return result;
}
function violation(s) {
  if (s.retired && s.winner === 'deadline' && s.liveAtDeadline)
    return 'live lexical frames admitted clean retirement';
  if (s.retired && (s.executing || s.accepted))
    return 'physical lease admitted clean retirement';
  return null;
}
function explore(mode) {
  const queue = [[initial, []]], seen = new Set([key(initial)]);
  let edges = 0, first = null;
  const outcomes = new Set();
  for (let i=0; i<queue.length; i++) {
    const [s, path] = queue[i];
    const bad = violation(s);
    if (bad && !first) first = {bad, path};
    if (s.phase === 'TERMINAL' && !s.accepted && !s.executing) {
      if (s.retired) outcomes.add(s.winner === 'normal' ? 'normal-clean' : 'initial-deadline-clean');
      if (s.quarantine) outcomes.add('live-deadline-quarantine');
    }
    for (const [action, t] of successors(s, mode)) {
      edges++;
      if (!seen.has(key(t))) { seen.add(key(t)); queue.push([t, [...path, action]]); }
    }
  }
  return {states:seen.size, edges, first, outcomes:[...outcomes].sort()};
}
const safe = explore('gated');
assert.equal(safe.first, null);
assert.deepEqual(safe.outcomes, ['initial-deadline-clean','live-deadline-quarantine','normal-clean']);
console.log('GATED', JSON.stringify(safe));
for (const mode of ['split','omit-waiting','omit-wrapper']) {
  const result = explore(mode);
  assert.ok(result.first, `${mode} must yield counterexample`);
  console.log('MUTATION', mode, JSON.stringify(result));
}
console.log('DEADLINE_RETIREMENT_REFERENCE_PASS');
