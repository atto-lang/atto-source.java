// Portable mathematical reference for #2814. This does not run the Java compiler.
// Run: node ci/formal/named-range-reference.mjs
function verifyNamedRanges() {
  const counts={predicateComparisons:0, emptyIntervals:0, partitionChecks:0, mutants:{wrappedBelow:0,wrappedAbove:0,exclusiveBetween:0,swapReversed:0}};
  function require(ok, message){if(!ok)throw new Error(message);}
  function runDomain(bits, values) {
    const min=-(1n<<BigInt(bits-1)), max=(1n<<BigInt(bits-1))-1n;
    const ops=["EXACT","BETWEEN","BELOW","ABOVE","AT_MOST","AT_LEAST"];
    function interval(op,a,b){switch(op){case "EXACT":return [a,a];case "BETWEEN":return [a,b];case "BELOW":return [min,a-1n];case "ABOVE":return [a+1n,max];case "AT_MOST":return [min,a];case "AT_LEAST":return [a,max];default:throw new Error("unknown op");}}
    function predicate(op,x,a,b){switch(op){case "EXACT":return x===a;case "BETWEEN":return a<=x&&x<=b;case "BELOW":return x<a;case "ABOVE":return x>a;case "AT_MOST":return x<=a;case "AT_LEAST":return x>=a;default:throw new Error("unknown op");}}
    const contains=(x,lo,hi)=>lo<=x&&x<=hi;
    for(const a of values) for(const op of ops) for(const b of (op==="BETWEEN"?values:[a])){
      const [lo,hi]=interval(op,a,b);
      const empty=lo>hi;
      require(empty===((op==="BELOW"&&a===min)||(op==="ABOVE"&&a===max)||(op==="BETWEEN"&&a>b)),"empty interval");
      if(empty)counts.emptyIntervals++;
      else require(min<=lo&&hi<=max,"bounds");
      for(const x of values){
        const expected=predicate(op,x,a,b);
        require(contains(x,lo,hi)===expected,"predicate mismatch: "+op);
        counts.predicateComparisons++;
        if(op==="BELOW"&&contains(x,min,BigInt.asIntN(bits,a-1n))!==expected)counts.mutants.wrappedBelow++;
        if(op==="ABOVE"&&contains(x,BigInt.asIntN(bits,a+1n),max)!==expected)counts.mutants.wrappedAbove++;
        if(op==="BETWEEN"&&(a<=x&&x<b)!==expected)counts.mutants.exclusiveBetween++;
        if(op==="BETWEEN"&&contains(x,a<b?a:b,a<b?b:a)!==expected)counts.mutants.swapReversed++;
      }
    }
    for(const a of values)for(const x of values){
      const classes=["BELOW","EXACT","ABOVE"].filter(op=>contains(x,...interval(op,a,a)));
      require(classes.length===1,"partition overlap or gap");
      require((classes[0]==="BELOW")=== (x<a),"partition classification");
      counts.partitionChecks++;
    }
  }
  for(const bits of [4,5,6])runDomain(bits,Array.from({length:2**bits},(_,i)=>BigInt(i-2**(bits-1))));
  const min=-(1n<<63n),max=(1n<<63n)-1n;
  runDomain(64,[min,min+1n,min+2n,-2n,-1n,0n,1n,2n,max-2n,max-1n,max]);
  for(const [name,count] of Object.entries(counts.mutants))require(count>0,"undetected mutant "+name);
  return counts;
}
console.log('NAMED_RANGE_REFERENCE_PASS '+JSON.stringify(verifyNamedRanges()));
