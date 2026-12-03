// Independent bounded reference: run with node verify-eligible-fifo.mjs
// Abstract queue only: no production runtime, concurrency, reservation admission or liveness proof.
function verify() {
  "use strict";
  // Finite abstract model of stable eligible FIFO removal, not the runtime.
  const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  const check=(ok,msg)=>{if(!ok)throw Error(msg)};
  function* perms(a){if(!a.length){yield [];return}for(let i=0;i<a.length;i++)for(const rest of perms(a.filter((_,j)=>i!==j)))yield [a[i],...rest]}
  function poll(queue,pins,fail=false,mode="correct"){
    const remaining=queue.slice();
    let index=0;
    while(index<remaining.length && pins.has(remaining[index]))index++;
    if(mode==="head-only"&&index>0)return {selected:null,remaining};
    if(mode==="rotate"&&index>0&&index<remaining.length) {
      remaining.push(...remaining.splice(0,index));index=0;
    }
    if(index===remaining.length)return {selected:null,remaining};
    const selected=remaining[index];
    if(fail&&mode!=="unlink-before-receipt")return {selected:null,remaining};
    remaining.splice(index,1);
    return {selected:fail?null:selected,remaining};
  }
  function oracle(queue,pins,fail=false){
    const eligible=queue.filter(x=>!pins.has(x));
    const selected=fail||!eligible.length?null:eligible[0];
    return {selected,remaining:queue.filter(x=>x!==selected)};
  }
  let configs=0,polls=0,releases=0,drains=0;
  const mutants={"head-only":0,"rotate":0,"unlink-before-receipt":0};
  for(let n=0;n<=6;n++)for(const queue of perms(Array.from({length:n},(_,i)=>i)))for(let mask=0;mask<(1<<n);mask++){
    configs++;
    const pins=new Set(queue.filter(x=>(mask&(1<<x))!==0));
    for(const fail of [false,true]){
      const expected=oracle(queue,pins,fail);
      check(eq(poll(queue,pins,fail),expected),"poll mismatch");polls++;
      for(const mutant of Object.keys(mutants))if(!eq(poll(queue,pins,fail,mutant),expected))mutants[mutant]++;
    }
    for(const x of pins){
      const released=new Set(pins);released.delete(x);
      check(eq(poll(queue,released),oracle(queue,released)),"release mismatch");
      releases++;
    }
    let q=queue.slice(),actual=[];
    for(;;){const step=poll(q,pins);if(step.selected===null)break;actual.push(step.selected);q=step.remaining}
    check(eq(actual,queue.filter(x=>!pins.has(x)))&&eq(q,queue.filter(x=>pins.has(x))),"stable drain mismatch");drains++;
  }
  for(const n of Object.values(mutants))check(n>0,"mutation survived");
  return {configs,polls,releases,drains,mutants};
}
console.log(JSON.stringify(verify()));
