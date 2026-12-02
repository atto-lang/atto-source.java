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
  return {states:seen.size,transitions,commutingPairs,terminalNoops,completed,projectionChecks};
}
console.log(JSON.stringify(checkCompletionProduct()));
