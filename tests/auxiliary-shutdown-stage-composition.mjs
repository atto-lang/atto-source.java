// Finite reference: ordered shutdown failure accumulation, not Java refinement.
// Segment summary keeps the raw ordered failures because local suppression
// otherwise loses identities needed by the global primary-error decision.
function verify(){
  const names=["http","async","stdio","vm"];
  function segment(values,start,end){return values.slice(start,end).map((id,k)=>({id,stage:start+k})).filter(x=>x.id!==0);}
  function finish(events){const primary=events[0]?.id??0;return {primary,suppressed:events.slice(1).filter(x=>x.id!==primary).map(x=>x.id),labels:events.map(x=>names[x.stage]),quarantine:events.length!==0};}
  function direct(values){let primary=0,suppressed=[],labels=[];for(let i=0;i<values.length;i++){const id=values[i];if(!id)continue;labels.push(names[i]);if(!primary)primary=id;else if(id!==primary)suppressed.push(id);}return {primary,suppressed,labels,quarantine:primary!==0};}
  const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  let vectors=0,partitions=0,associations=0;const mutants={localDedup:0,reverseSegments:0,dropEmptyPrimary:0};
  for(let n=0;n<256;n++){
    const values=Array.from({length:4},(_,i)=>(n>>(2*i))&3),expected=direct(values);vectors++;
    for(let i=0;i<=4;i++)for(let j=i;j<=4;j++){
      const a=segment(values,0,i),b=segment(values,i,j),c=segment(values,j,4);
      const left=a.concat(b).concat(c),right=a.concat(b.concat(c));
      if(!eq(left,right)||!eq(finish(left),expected))throw Error("composition mismatch");
      partitions++;associations+=2;
      const dedup=s=>s.filter((x,k)=>k===0||x.id!==s[0].id);
      if(!eq(finish(dedup(a).concat(dedup(b),dedup(c))),expected))mutants.localDedup++;
      if(!eq(finish(c.concat(b,a)),expected))mutants.reverseSegments++;
      if(!eq(finish(a.length?a.concat(b,c):[]),expected))mutants.dropEmptyPrimary++;
    }
  }
  if(vectors!==256||partitions!==3840||Object.values(mutants).some(n=>n===0))throw Error("incomplete controls");
  return {vectors,partitions,associations,mutants};
}
console.log(JSON.stringify(verify()));
