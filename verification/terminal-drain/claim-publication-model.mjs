import assert from 'node:assert/strict';
function verifyClaimModel(){
  // Two abstract handle generations. Publication and barrier opening are
  // separate events; each exact-address claim is atomic. No JVM memory-model proof.
  // phase 0 live, 1 cleaning, 2 success published, 3 failure pending,
  // 4 success barrier open, 5 failure barrier open; count records claims.
  const events=["stop","success","failure","open","claim0","claim1"];
  const initial=[0,0,0,0],key=s=>s.join(",");
  function step(s,i,e,mutation=""){
    const t=s.slice(),j=2*i,p=s[j],n=s[j+1];
    if(e==="stop"&&p===0)t[j]=1;
    if(e==="success"&&p===1)t[j]=2;
    if(e==="failure"&&p===1)t[j]=3;
    if(e==="open"&&(p===2||p===3))t[j]=p+2;
    if(e.startsWith("claim")){
      const exact=Number(e.slice(5))===i;
      const ready=p===4||(mutation==="early"&&p===2)||(mutation==="failure"&&p===5);
      if((exact||mutation==="identity")&&ready&&(n===0||mutation==="replay"))t[j+1]++;
    }
    return t;
  }
  function check(s,t,i,e){
    const j=i*2,k=(1-i)*2,p=s[j],n=s[j+1];
    if(t[k]!==s[k]||t[k+1]!==s[k+1])throw Error("peer mutation");
    if(t[j+1]>1||t[j+1]<n)throw Error("nonlinear claim");
    if(t[j+1]!==n){
      if(p!==4||Number(e.slice(5))!==i||n!==0)throw Error("unauthorized claim");
    }
    if(e===`claim${i}`&&p===4&&n===0&&t[j+1]!==1)throw Error("eligible claim missing");
  }
  const states=[initial],seen=new Set([key(initial)]);
  let edges=0,accepted=0,denied=0;
  for(let j=0;j<states.length;j++)for(let i=0;i<2;i++)for(const e of events){
    const s=states[j],t=step(s,i,e);check(s,t,i,e);edges++;
    if(e.startsWith("claim")){if(t[i*2+1]!==s[i*2+1])accepted++;else denied++;}
    const k=key(t);if(!seen.has(k)){seen.add(k);states.push(t);}
  }
  const witnesses={};
  for(const m of ["early","failure","identity","replay"]){
    let count=0;for(const s of states)for(let i=0;i<2;i++)for(const e of events){
      try{check(s,step(s,i,e,m),i,e);}catch{count++;}
    }
    if(!count)throw Error("undetected "+m);witnesses[m]=count;
  }
  return {states:states.length,edges,accepted,denied,witnesses};
}
const result=verifyClaimModel();
assert.deepEqual(result,{"states":49,"edges":588,"accepted":14,"denied":182,"witnesses":{"early":14,"failure":14,"identity":14,"replay":14}});
console.log(JSON.stringify(result));
