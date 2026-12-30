// Abstract scheduler terminal/deadline interleavings. No Java memory-model claim.
// QI/QR distinguish initial from resumed queued turns; the dispatch count is
// abstracted to a single reservation. A deadline can stop an admitted turn,
// but cannot execute lexical cleanup on the timer thread.
import assert from 'node:assert/strict';
const key = s => JSON.stringify(s);
const start = {p:'NEW', dispatch:0, executing:0, quarantine:0, lateLatch:0,
  liveDeadline:0, outcome:0, retire:0, receipt:0};
const live = p => ['RUN','WAIT','QR'].includes(p);
function successors(s, mutation) {
  const a=[]; const add=(label,delta)=>a.push([label,{...s,...delta}]);
  if(s.p==='NEW') add('initial admission',{p:'QI',dispatch:1});
  if(s.p==='WAIT'&&!s.executing&&!s.dispatch) add('resume admission',{p:'QR',dispatch:1});
  if(['QI','QR'].includes(s.p)&&s.dispatch&&!s.executing) add('carrier enters',{p:'RUN',executing:1});
  if(s.p==='RUN'&&s.executing) {
    add('suspend',{p:'WAIT'});
    add('normal terminal',{p:'TERM',outcome:1});
  }
  if(s.executing&&['WAIT','TERM'].includes(s.p)) add('carrier leaves',{executing:0});
  if(s.dispatch&&!s.executing&&['WAIT','TERM'].includes(s.p)) add('dispatch releases',{dispatch:0});
  if(s.p!=='TERM') {
    const l=Number(live(s.p));
    add('deadline wins',{p:'TERM',liveDeadline:l,
      quarantine:mutation==='split-deadline'?0:l,lateLatch:mutation==='split-deadline'?l:0});
  }
  if(s.lateLatch) add('late quarantine latch',{quarantine:1,lateLatch:0});
  if(s.p==='TERM'&&!s.outcome) add('terminal outcome installed',{outcome:1});
  if(s.p==='TERM'&&!s.quarantine&&!s.executing&&(!s.dispatch||mutation==='ignore-dispatch')&&!s.retire)
    add('claim clean retirement',{retire:1});
  if(s.retire===1) add('physical retirement callback returns',{retire:2});
  if(s.p==='TERM'&&!s.executing&&!s.receipt&&(s.outcome||mutation==='ignore-outcome')&&
      (s.quarantine||s.retire===2||(mutation==='ignore-callback'&&s.retire===1)))
    add('publish terminal receipt',{receipt:s.quarantine?2:1});
  return a;
}
function violations(s){
  const v=[];
  if(s.retire&&s.liveDeadline) v.push('live-deadline-clean-retirement');
  if(s.retire&&(s.executing||s.dispatch)) v.push('physical-work-retirement');
  if(s.receipt&&!s.outcome) v.push('receipt-before-outcome');
  if(s.receipt===1&&s.retire!==2) v.push('receipt-before-callback');
  if(s.receipt===1&&s.liveDeadline) v.push('live-deadline-clean-receipt');
  return v;
}
function explore(mutation){
  const seen=new Map([[key(start),[]]]), queue=[start], witnesses={}; let edges=0,clean=0,quarantine=0;
  for(let i=0;i<queue.length;i++){
    const s=queue[i], path=seen.get(key(s));
    for(const v of violations(s)) if(!(v in witnesses)) witnesses[v]=path;
    if(s.receipt===1) clean++; if(s.receipt===2) quarantine++;
    for(const [label,t] of successors(s,mutation)){
      edges++;const k=key(t);if(!seen.has(k)){seen.set(k,[...path,label]);queue.push(t);}
    }
  }
  return {states:seen.size,edges,clean,quarantine,witnesses};
}
const base=explore('none');
assert.deepEqual(base.witnesses,{});assert.ok(base.clean>0&&base.quarantine>0);
console.log('baseline',JSON.stringify(base));
for(const [mutation,expected] of [['split-deadline','live-deadline-clean-retirement'],['ignore-dispatch','physical-work-retirement'],['ignore-outcome','receipt-before-outcome'],['ignore-callback','receipt-before-callback']]){
  const result=explore(mutation);assert.ok(result.witnesses[expected],mutation);
  console.log(mutation,JSON.stringify(result));
}
console.log('ATTO_DEADLINE_RETIREMENT_REFERENCE_PASS mutations=4');
