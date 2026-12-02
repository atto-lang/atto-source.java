// Abstract serialized claim/commit model, two contenders, one grant, depth seven.
// Assumes atomic trusted observations; no actual export, policy change or TOCTOU proof.
function verifyGrantTransitions(){
 const actions=["claim0","claim1","commit0","commit1","revoke","drift","loseRunner","restore","abort0","abort1"];
 const initial={grant:"unused",owner:-1,valid:true,epoch:0,claimEpoch:-1,exports:0,revoked:false,bad:false};
 const mutants=["reuse","noOwner","noRecheck","noRevocation","noEpoch"];
 function step(s,a,m="none"){
  const t={...s},id=Number(a.at(-1));
  if(a.startsWith("claim")&&s.grant==="unused"&&s.valid){t.grant="claimed";t.owner=id;t.claimEpoch=s.epoch;}
  if(a.startsWith("commit")&&s.grant==="claimed"&&(s.owner===id||m==="noOwner")&&(s.valid||m==="noRecheck")&&(s.epoch===s.claimEpoch||m==="noEpoch")){
   t.exports++;t.bad=s.bad||s.owner!==id||!s.valid||s.revoked||s.epoch!==s.claimEpoch||t.exports>1;t.grant=m==="reuse"?"unused":"consumed";t.owner=-1;t.claimEpoch=-1;
  }
  if(a.startsWith("abort")&&s.grant==="claimed"&&s.owner===id){t.grant="revoked";t.owner=-1;t.claimEpoch=-1;}
  if(a==="revoke"){t.revoked=true;if((s.grant==="unused"||s.grant==="claimed")&&m!=="noRevocation"){t.grant="revoked";t.owner=-1;t.claimEpoch=-1;}}
  if(a==="drift"){t.valid=false;t.epoch++;}
  if(a==="loseRunner")t.valid=false;
  if(a==="restore")t.valid=true;
  return t;
 }
 function explore(m){
  const key=s=>JSON.stringify(s);
  let layer=[initial],seen=new Set([key(initial)]),edges=0,violations=0,commits=0,revocations=0;
  for(let depth=0;depth<7;depth++){
   const next=[];
   for(const s of layer)for(const a of actions){const t=step(s,a,m);edges++;if(t.bad)violations++;if(t.exports>s.exports)commits++;if(t.grant==="revoked"&&s.grant!=="revoked")revocations++;const k=key(t);if(!seen.has(k)){seen.add(k);next.push(t);}}
   layer=next;
  }
  return {states:seen.size,edges,violations,commits,revocations};
 }
 const baseline=explore("none"),detected=Object.fromEntries(mutants.map(m=>[m,explore(m).violations]));
 if(baseline.violations||!baseline.commits||!baseline.revocations||Object.values(detected).some(x=>x===0))throw Error("vacuous or unsafe model");
 return {baseline,detected};
}
console.log('CI_GRANT_TRANSITIONS_PASS '+JSON.stringify(verifyGrantTransitions()));
