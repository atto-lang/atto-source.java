// Finite normalized-path nearest-manifest reference, not compiler execution.
function nearestManifestReference() {
  const roots=["","a","a/b","ab","a/b/c"];
  const alphabet=["a","b","c","ab"];
  const dirs=[""];
  let frontier=[""];
  for(let depth=1;depth<=4;depth++){frontier=frontier.flatMap(p=>alphabet.map(x=>p?p+"/"+x:x));dirs.push(...frontier);}
  let orders=0,checks=0,naivePrefixWitnesses=0,firstMatchWitnesses=0;
  function visit(order,remaining) {
    orders++;
    for(const dir of dirs){
      const unit=dir?dir+"/unit.atto":"unit.atto";
      const actual=order.filter(r=>r===""||unit.startsWith(r+"/")).sort((a,b)=>b.length-a.length)[0]??null;
      let expected=null;
      const segments=dir?dir.split("/"):[];
      for(let n=segments.length;n>=0;n--){
        const ancestor=segments.slice(0,n).join("/");
        if(order.includes(ancestor)){expected=ancestor;break;}
      }
      if(actual!==expected)throw Error("nearest manifest mismatch");
      const naive=order.filter(r=>unit.startsWith(r)).sort((a,b)=>b.length-a.length)[0]??null;
      if(naive!==expected)naivePrefixWitnesses++;
      const first=order.find(r=>r===""||unit.startsWith(r+"/"))??null;
      if(first!==expected)firstMatchWitnesses++;
      checks++;
    }
    for(const r of remaining)visit([...order,r],remaining.filter(x=>x!==r));
  }
  visit([],roots);
  if(orders!==326||checks!==111166||!naivePrefixWitnesses||!firstMatchWitnesses)throw Error("incomplete model");
  return {orders,units:dirs.length,checks,naivePrefixWitnesses,firstMatchWitnesses};
}
console.log('NEAREST_MANIFEST_REFERENCE_PASS '+JSON.stringify(nearestManifestReference()));
