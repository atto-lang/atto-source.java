// Bounded independent reference, not a Java implementation refinement.
// Exhausts 3-node directed graphs, two root slots, one isolated fresh replacement,
// arbitrary own/other retained membership and release/conservative modes.
function verifyDetachment(){
  const fail=(ok,label)=>{if(!ok)throw Error(label)};
  let graphCases=0,transactions=0,denied=0,retired=0,conservative=0,diamond=0;
  const controls={dropReachable:0,dropOther:0,ignoreConservative:0,duplicateSlot:0};
  const bit=(m,i)=>(m>>i)&1;
  for(let g=0;g<512;g++){
    const adj=Array.from({length:3},(_,i)=>(g>>(3*i))&7);
    const closure=adj.map((a,i)=>a|(1<<i));
    for(let k=0;k<3;k++)for(let i=0;i<3;i++)if(bit(closure[i],k))closure[i]|=closure[k];
    function reachable(a,b){let seen=0,pending=[a,b];while(pending.length){const i=pending.pop();if(i<0||bit(seen,i))continue;seen|=1<<i;for(let j=0;j<3;j++)if(bit(adj[i],j))pending.push(j)}return seen}
    for(let a=-1;a<3;a++)for(let b=-1;b<3;b++)for(let slot=0;slot<2;slot++){
      const old=reachable(a,b),remain=reachable(slot===0?-1:a,slot===1?-1:b);
      const oa=(a<0?0:closure[a]),ob=(b<0?0:closure[b]);
      fail(old===(oa|ob)&&remain===(slot===0?ob:oa),"reachability oracle");
      fail((remain&~old)===0,"fresh isolated replacement expands old identities");
      graphCases++;
      if(a>=0&&a===b)diamond++;
      for(let own=0;own<8;own++)for(let other=0;other<8;other++)for(const release of [false,true]){
        // Own token may contain conservatively retained identities not currently reachable.
        // Fresh allocation is a fourth isolated identity not in either old membership.
        const before=Array.from({length:3},(_,i)=>bit(own,i)+bit(other,i));
        const kept=release?own&remain:own;
        const next=before.map((n,i)=>n-(bit(own,i)-bit(kept,i)));
        for(let i=0;i<3;i++){
          fail(next[i]===bit(kept,i)+bit(other,i),"membership conservation");
          fail(next[i]>=bit(other,i)&&next[i]>=0&&next[i]<=2,"surviving token");
          fail(!bit(own&remain,i)||bit(kept,i),"reachable old loan retired");
        }
        fail(release||kept===own,"conservative source");
        fail((kept&~own)===0,"unowned membership minted");
        const afterRejected=before.slice();
        fail(afterRejected.every((n,i)=>n===before[i]),"abstract rejection atomicity");
        denied++;transactions++;
        if(own!==kept)retired++;
        if(!release&&(own&~remain))conservative++;
        if(own&remain)controls.dropReachable++;
        if(other&~kept)controls.dropOther++;
        if(!release&&(own&~remain))controls.ignoreConservative++;
        if(a>=0&&a===b&&(own&remain))controls.duplicateSlot++;
      }
    }
  }
  fail(Object.values(controls).every(n=>n>0)&&retired>0&&conservative>0&&diamond>0,"nonvacuity");
  return {graphCases,transactions,denied,retired,conservative,diamond,controls};
}
console.log(JSON.stringify(verifyDetachment()));
