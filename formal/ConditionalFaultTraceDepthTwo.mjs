// Portable finite reference only: not an executed Atto guest or arbitrary-depth proof.
function runConditionalFaultReference() {
  // Complete depth-two tree: predicates 0,1,2; leaves 0..3.
  // Predicate values false,true,fault; leaf values -1,+1,fault.
  const vectors=(n,k)=>Array.from({length:k**n},(_,i)=>Array.from({length:n},(_,j)=>Math.floor(i/k**j)%k));
  const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  function oracle(c,l,p) {
    if(c[0]===2)return {trace:["c0"],out:"condition0"};
    const left=Boolean(c[0])!==Boolean(p[0]), branch=left?1:2;
    if(c[branch]===2)return {trace:["c0","c"+branch],out:"condition"+branch};
    const leaf=2*(branch-1)+(Boolean(c[branch])!==Boolean(p[branch])?0:1);
    return {trace:["c0","c"+branch,"l"+leaf],out:l[leaf]===2?"leaf"+leaf:l[leaf]===0?-1:1};
  }
  function evaluate(c,l,p,mut="none") {
    const trace=[];
    function visit(i) {
      if(i>=3){const j=i-3;trace.push("l"+j);return l[j]===2?"leaf"+j:l[j]===0?-1:1;}
      trace.push("c"+i);
      if(mut==="duplicate-predicate")trace.push("c"+i);
      if(c[i]===2 && !(mut==="ignore-root-fault"&&i===0) && !(mut==="ignore-inner-fault"&&i!==0))return "condition"+i;
      const yes=(c[i]===1)!==(mut==="ignore-polarity"?false:Boolean(p[i]));
      const chosen=2*i+(yes?1:2),other=2*i+(yes?2:1);
      if(mut==="eager-other-arm")visit(other);
      return visit(chosen);
    }
    const out=visit(0);return {trace,out};
  }
  const mutants=["duplicate-predicate","ignore-root-fault","ignore-inner-fault","ignore-polarity","eager-other-arm"];
  const detections=Object.fromEntries(mutants.map(m=>[m,0]));
  let cases=0,conditionFaults=0,leafFaults=0,successes=0;
  for(const c of vectors(3,3))for(const l of vectors(4,3))for(const p of vectors(3,2)){
    const expected=oracle(c,l,p),actual=evaluate(c,l,p);
    if(!eq(expected,actual))throw Error("reference disagreement");
    cases++;
    if(typeof expected.out==="number")successes++;
    else if(expected.out.startsWith("condition"))conditionFaults++;
    else leafFaults++;
    for(const m of mutants)if(!eq(expected,evaluate(c,l,p,m)))detections[m]++;
  }
  if(cases!==17496 || conditionFaults+leafFaults+successes!==cases || Object.values(detections).some(n=>n===0))throw Error("coverage failure");
  return {cases,conditionFaults,leafFaults,successes,detections};
}
console.log(JSON.stringify(runConditionalFaultReference()));
