// Abstract two-child RELIABLE fanout model; not Java implementation refinement.
// A terminal cancellation claim and physical revocation are distinct events.
import assert from 'node:assert/strict';
const P=0, C=1, R=2, E=3, S=4, X=5;
// P pending; C cancel claimed; R revoked; E failed; S committed; X revoke failed.
const start=[P,P,0]; // final field: 0 no receipt, 1 failed receipt, 2 quarantine receipt
const key=s=>s.join(',');
function steps(s,fixed){
  const out=[];
  for(let i=0;i<2;i++){
    for(const [from,to,label] of [[P,C,'claim cancellation'],[C,R,'finish revocation'],[C,X,'revocation throws'],[P,E,'child fails'],[P,S,'child commits']]){
      if(s[i]!==from)continue;
      const next=s.slice();next[i]=to;out.push([`${label} ${i}`,next]);
    }
  }
  if(s[2]===0&&s.slice(0,2).includes(E)){
    // Local pending children must first be claimed; this model separates claim
    // from the hook, including an independently racing cancellation.
    const children=s.slice(0,2);
    if(fixed?children.every(x=>[R,E,S,X].includes(x)):children.every(x=>x!==P)){
      const next=s.slice();next[2]=fixed&&children.includes(X)?2:1;
      out.push(['publish failure receipt',next]);
    }
  }
  return out;
}
function violation(s){
  const children=s.slice(0,2);
  return s[2]===1&&children.some(x=>x===P||x===C||x===X);
}
function explore(fixed){
  const q=[{s:start,trace:[]}],seen=new Set([key(start)]);let transitions=0, counterexample=null, quarantine=false, partial=false;
  for(let pos=0;pos<q.length;pos++){
    const {s,trace}=q[pos];
    if(violation(s)&&counterexample===null)counterexample=trace;
    if(s[2]===2)quarantine=true;
    if(s[2]===1&&s.includes(S)&&s.includes(E))partial=true;
    for(const [action,next] of steps(s,fixed)){
      transitions++;
      if(!seen.has(key(next))){seen.add(key(next));q.push({s:next,trace:[...trace,action]});}
    }
  }
  return {states:seen.size,transitions,counterexample,quarantine,partial};
}
const old=explore(false),fixed=explore(true);
assert.ok(old.counterexample,'legacy mutation must expose early receipt');
assert.equal(fixed.counterexample,null,'receipt must follow physical revocation');
assert.ok(fixed.quarantine,'throwing revoker must remain distinguishable');
assert.ok(fixed.partial,'committed sibling must not be recalled');
console.log(JSON.stringify({legacy:old,repaired:fixed},null,2));
console.log('ATTO_RELIABLE_RECEIPT_MODEL_PASS');
