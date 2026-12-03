// Independent finite abstract completion-lifecycle product. Not a runtime refinement.
function checkCompletionProduct(){
  const width=3;
  // Abstract lifecycle only: 0 absent, 1 queued, 2 running, 3 success,
  // 4 failure, 5 cancellation. No transport, credentials or runtime claims.
  const next=[
    [1,0,0,0,0],
    [1,2,1,1,5],
    [2,2,3,4,5],
    [3,3,3,3,3],
    [4,4,4,4,4],
    [5,5,5,5,5]
  ];
  const terminal=s=>s>=3;
  function ref(s,a){
    if(s===0&&a===0)return 1;
    if(s===1&&a===1)return 2;
    if(s===2&&a===2)return 3;
    if(s===2&&a===3)return 4;
    if((s===1||s===2)&&a===4)return 5;
    return s;
  }
  const key=s=>s.join(",");
  function apply(s,i,a){const n=s.slice();n[i]=next[s[i]][a];return n}
  function check(b,l){if(!b)throw Error(l)}
  const initial=[0,0,0], queue=[initial], seen=new Set([key(initial)]);
  let transitions=0,commutingPairs=0,terminalNoops=0,completed=0;
  for(let k=0;k<queue.length;k++){
    const s=queue[k];
    for(let i=0;i<width;i++)for(let a=0;a<5;a++){
      const n=apply(s,i,a);
      check(n[i]===ref(s[i],a),"table/ref disagreement");
      check(n.every((v,j)=>j===i||v===s[j]),"independent projection");
      check(n[i]>=s[i],"nonmonotone stage");
      if(terminal(s[i])){check(n[i]===s[i],"terminal not absorbing");terminalNoops++}
      if(!terminal(s[i])&&terminal(n[i]))completed++;
      if(!seen.has(key(n))){seen.add(key(n));queue.push(n)}
      transitions++;
      for(let j=0;j<width;j++)if(j!==i)for(let b=0;b<5;b++){
        check(key(apply(n,j,b))===key(apply(apply(s,j,b),i,a)),"distinct slots do not commute");
        commutingPairs++;
      }
    }
  }
  check(seen.size===6**width,"product reachability");
  // Independently enumerate all local states, then lift them to the Cartesian
  // product. Each possible local edge must appear at every independent context.
  let projectionChecks=0;
  for(let i=0;i<width;i++)for(let p=0;p<6;p++)for(let q=0;q<6;q++)for(let r=0;r<6;r++){
    const s=[p,q,r];check(seen.has(key(s)),"unreachable Cartesian state");
    for(let a=0;a<5;a++){check(apply(s,i,a)[i]===ref(s[i],a),"projection");projectionChecks++}
  }
  check(completed>0&&terminalNoops>0,"vacuous lifecycle");
  // Distinct-slot commutativity does not license reordering same-slot
  // completion/cancellation. Exhaust each local history up to five actions.
  function oracle(s,a){
    switch(a){
      case 0:return s===0?1:s;
      case 1:return s===1?2:s;
      case 2:return s===2?3:s;
      case 3:return s===2?4:s;
      case 4:return s===1||s===2?5:s;
      default:throw Error("unknown abstract operation");
    }
  }
  let localHistories=0,localEdges=0,localSettlements=0,localTerminalSteps=0,sameSlotOrderSensitivePairs=0,mutantsKilled=0;
  function visit(s,r,depth,settlements){
    localHistories++;
    check(s===r,"local history differs from oracle");
    check(settlements<=1,"duplicate local terminal transition");
    if(depth===5)return;
    for(let a=0;a<5;a++){
      const n=next[s][a],expected=oracle(r,a);
      localEdges++;
      if(terminal(s)){localTerminalSteps++;check(n===s,"post-terminal change")}
      const entered=!terminal(s)&&terminal(n)?1:0;
      localSettlements+=entered;
      visit(n,expected,depth+1,settlements+entered);
    }
  }
  function agrees(table){
    for(let s=0;s<6;s++)for(let a=0;a<5;a++)
      if(table[s][a]!==oracle(s,a))return false;
    return true;
  }
  check(agrees(next),"local transition oracle");
  for(let s=0;s<6;s++){
    visit(s,s,0,0);
    for(let a=0;a<5;a++)for(let b=0;b<5;b++){
      const x=next[next[s][a]][b],y=next[next[s][b]][a];
      check(x===oracle(oracle(s,a),b)&&y===oracle(oracle(s,b),a),"same-slot order");
      if(x!==y)sameSlotOrderSensitivePairs++;
    }
    for(let a=0;a<5;a++)for(let alt=0;alt<6;alt++)if(alt!==next[s][a]){
      const mutant=next.map(row=>row.slice());
      mutant[s][a]=alt;
      check(!agrees(mutant),"single-cell mutant survived");
      mutantsKilled++;
    }
  }
  check(sameSlotOrderSensitivePairs>0&&mutantsKilled===150,"vacuous order or mutation test");
  return {states:seen.size,transitions,commutingPairs,terminalNoops,completed,projectionChecks,localHistories,localEdges,localSettlements,localTerminalSteps,sameSlotOrderSensitivePairs,mutantsKilled};
}
console.log(JSON.stringify(checkCompletionProduct()));
