// Independent algebraic reference, not TypeChecker refinement.
// Domain: empty, three representative numeric widths, conflict; nonnumeric annotations exempt this gate.
// Pair and triple closure establish associative reduction on the modeled domain; arbitrary sequence lengths follow by induction.
// Actual source-width provenance, indirect calls, and backend execution remain separate obligations.
function verifyChannelSummary() {
  const values=[0,1,2,3,4], explicit=[-1,0,1,2,3];
  const join=(a,b)=>a===0?b:b===0?a:a===b?a:4;
  const concrete=v=>v===0?[]:v===4?[1,2,3]:[v];
  const abstract=s=>s.size===0?0:s.size===1?[...s][0]:4;
  const oracle=(a,b)=>abstract(new Set([...concrete(a),...concrete(b)]));
  const product=(a,b)=>[join(a[0],b[0]),join(a[1],b[1])];
  const equal=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  const check=(x,m)=>{if(!x)throw Error(m)};
  let pairChecks=0, tripleChecks=0, productChecks=0, cases=0, partitionChecks=0;
  const mutants={resetUnknown:0,forgetConflict:0,mergeSlots:0,ignoreExplicit:0,lastWins:0};
  for(const a of values)for(const b of values){
    check(join(a,b)===oracle(a,b),"pair abstraction");
    check(join(a,b)===join(b,a),"commutativity");
    pairChecks++;
    for(const c of values){
      check(join(join(a,b),c)===join(a,join(b,c)),"associativity");
      tripleChecks++;
    }
  }
  const states=values.flatMap(a=>values.map(b=>[a,b]));
  for(const a of states)for(const b of states)for(const c of states){
    check(equal(product(product(a,b),c),product(a,product(b,c))),"product associativity");
    productChecks++;
  }
  const alphabet=[0,1].flatMap(s=>[0,1,2,3].map(w=>[s,w]));
  const summarize=(args,fault="")=>{
    const result=[0,0];
    for(const [s,w] of args){
      const slot=fault==="mergeSlots"?0:s, old=result[slot];
      result[slot]=fault==="resetUnknown"&&w===0?0:
        fault==="forgetConflict"&&old===4?w:
        fault==="lastWins"&&w!==0?w:join(old,w);
    }
    return result;
  };
  const accept=(summary,annotations,fault="")=>summary.every((v,s)=>{
    const e=fault==="ignoreExplicit"?0:annotations[s];
    return e===-1||join(v,e)!==4;
  });
  const independentlyAccept=(args,annotations)=>annotations.every((e,s)=>{
    if(e===-1)return true;
    const widths=new Set(args.filter(([slot,w])=>slot===s&&w!==0).map(([,w])=>w));
    if(e!==0)widths.add(e);
    return widths.size<=1;
  });
  function walk(args){
    const whole=summarize(args);
    for(let i=0;i<=args.length;i++)for(let j=i;j<=args.length;j++){
      const a=summarize(args.slice(0,i)),b=summarize(args.slice(i,j)),c=summarize(args.slice(j));
      check(equal(whole,product(product(a,b),c))&&equal(whole,product(a,product(b,c))),"partition mismatch");
      partitionChecks++;
    }
    for(const a of explicit)for(const b of explicit){
      const e=[a,b], expected=independentlyAccept(args,e);
      check(accept(whole,e)===expected,"acceptance mismatch");
      cases++;
      for(const m of Object.keys(mutants))if(accept(summarize(args,m),e,m)!==expected)mutants[m]++;
    }
    if(args.length<4)for(const entry of alphabet)walk([...args,entry]);
  }
  walk([]);
  check(Object.values(mutants).every(n=>n>0),"mutation survived");
  return {pairChecks,tripleChecks,productChecks,cases,partitionChecks,mutants};
}
console.log(JSON.stringify(verifyChannelSummary()));
