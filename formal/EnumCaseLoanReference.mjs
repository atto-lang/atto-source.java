// Portable finite abstract contract: two stable owned roots, one lexical arm, immutable loans. No implementation refinement claim.
function verifyEnumCaseLoan(){
  const ops=["enter","exit","borrow0","borrow1","move0","move1","read0","read1","take0","take1","return0","return1","suspend","borrowTemporary"];
  const mutants=["moveBorrowed","suspendBorrowed","returnBorrowed","takeBorrowed","retainOnExit","temporaryRoot","crossSubjectBlock","readAfterExit"];
  const counts=Object.fromEntries(mutants.map(m=>[m,0])),accepted=Object.fromEntries(ops.map(a=>[a,0]));
  const key=s=>JSON.stringify(s);
  function transition(s,a,m=""){
    let [arm,owned,loans]=s,ok=false; const i=a.endsWith("1")?2:1;
    if(a==="enter"&&!arm){arm=1;ok=true;}
    else if(a==="exit"&&arm){arm=0;if(m!=="retainOnExit")loans=0;ok=true;}
    else if(a.startsWith("borrow")&&a!=="borrowTemporary"&&arm&&(owned&i)&&!(loans&i)){loans|=i;ok=true;}
    else if(a.startsWith("move")&&(owned&i)&&(!(loans&i)||m==="moveBorrowed")&&!(m==="crossSubjectBlock"&&loans)){owned&=~i;ok=true;}
    else if(a.startsWith("read")&&((arm&&(loans&i))||(m==="readAfterExit"&&!arm&&(owned&i))))ok=true;
    else if(a.startsWith("take")&&(loans&i)&&m==="takeBorrowed")ok=true;
    else if(a.startsWith("return")&&(loans&i)&&m==="returnBorrowed")ok=true;
    else if(a==="suspend"&&(!loans||m==="suspendBorrowed"))ok=true;
    else if(a==="borrowTemporary"&&arm&&m==="temporaryRoot"){loans|=1;ok=true;}
    return {ok,s:[arm,owned,loans]};
  }
  // Independent operation-specific postcondition and frame conditions.
  function conforms(before,a,out){
    const [arm,owned,loans]=before,[A,O,L]=out.s,b=a.endsWith("1")?2:1;
    let allow=false,expected=before;
    switch(a){
      case "enter":allow=arm===0;if(allow)expected=[1,owned,0];break;
      case "exit":allow=arm===1;if(allow)expected=[0,owned,0];break;
      case "borrow0":case "borrow1":allow=arm===1&&(owned&b)!==0&&(loans&b)===0;if(allow)expected=[arm,owned,loans+b];break;
      case "move0":case "move1":allow=(owned&b)!==0&&(loans&b)===0;if(allow)expected=[arm,owned-b,loans];break;
      case "read0":case "read1":allow=arm===1&&(loans&b)!==0;break;
      case "suspend":allow=loans===0;break;
      default:allow=false;
    }
    return out.ok===allow&&key(out.s)===key(expected)&&(!L||A===1)&&(L&O)===L;
  }
  const initial=[0,3,0],queue=[initial],seen=new Set([key(initial)]);let checks=0;
  for(let j=0;j<queue.length;j++)for(const a of ops){
    const s=queue[j],out=transition(s,a);if(!conforms(s,a,out))throw Error(`invariant ${key(s)} ${a}`);
    checks++;if(out.ok)accepted[a]++;const k=key(out.s);if(!seen.has(k)){seen.add(k);queue.push(out.s);}
    for(const m of mutants)if(!conforms(s,a,transition(s,a,m)))counts[m]++;
  }
  for(const a of ["enter","exit","borrow0","borrow1","move0","move1","read0","read1","suspend"])if(!accepted[a])throw Error(`missing positive ${a}`);
  if(Object.values(counts).some(n=>n===0))throw Error("surviving mutant");
  return {states:seen.size,checks,accepted,mutants:counts};
}
console.log(JSON.stringify(verifyEnumCaseLoan()));
