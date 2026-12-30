// Independent interval/guard reference. Not execution of the Java parser.
// Run: node formal/NamedRangePartitionReference.mjs
function namedRangeReference(){
  const assert=(v,m)=>{if(!v)throw Error(m)};
  const stats={templates:0,partitions:0,accepted:0,rejected:0,pointChecks:0,mutants:{touchingOverlap:0,wrappedFrontier:0,redundantWildcard:0}};
  function lower(op,a,b,min,max){switch(op){case "exact":return[a,a];case "between":return[a,b];case "below":return[min,a-1n];case "above":return[a+1n,max];case "atMost":return[min,a];case "atLeast":return[a,max];default:throw Error("bad op")}}
  function admit(spans,fallback,min,max,mutant=""){
    if(spans.some(([lo,hi])=>lo<min||hi>max||lo>hi))return false;
    const sorted=[...spans].sort((a,b)=>a[0]<b[0]?-1:a[0]>b[0]?1:0);
    let frontier=min,gap=false,last=null;
    for(const [lo,hi] of sorted){
      if(last!==null&&(mutant==="touchingOverlap"?lo<last:lo<=last))return false;
      if(lo>frontier)gap=true;
      frontier=mutant==="wrappedFrontier"&&hi===max?min:hi+1n;
      last=hi;
    }
    if(frontier<=max)gap=true;
    return fallback?(gap||mutant==="redundantWildcard"):!gap;
  }
  function check(spans,fallback,min,max){
    stats.partitions++;
    const valid=spans.every(([lo,hi])=>lo>=min&&hi<=max&&lo<=hi);
    // All integer points within each segment have identical membership.
    const boundaries=[min,max+1n];
    for(const [lo,hi] of spans){if(lo>min&&lo<=max)boundaries.push(lo);if(hi+1n>min&&hi+1n<=max)boundaries.push(hi+1n)}
    const points=[...new Set(boundaries)].sort((a,b)=>a<b?-1:a>b?1:0).filter(x=>x<=max);
    const hits=points.map(x=>spans.map(([lo,hi],i)=>lo<=x&&x<=hi?i:-1).filter(i=>i>=0));
    const gap=hits.some(h=>h.length===0);
    const expected=valid&&hits.every(h=>h.length<=1)&&(fallback?gap:!gap);
    assert(admit(spans,fallback,min,max)===expected,"admission mismatch");
    if(expected){stats.accepted++;for(let j=0;j<points.length;j++){const x=points[j],total=spans.length+(fallback?1:0);let lowered=total-1;for(let i=0;i<total-1;i++){const[lo,hi]=spans[i];if(lo<=x&&x<=hi){lowered=i;break}}assert(lowered===(hits[j][0]??spans.length),"residual arm mismatch");stats.pointChecks++}}else stats.rejected++;
    for(const mutant of Object.keys(stats.mutants))if(admit(spans,fallback,min,max,mutant)!==expected)stats.mutants[mutant]++;
  }
  function exercise(min,max,values,depth){
    const spans=[];
    for(const a of values){for(const op of ["exact","below","above","atMost","atLeast"]){const[lo,hi]=lower(op,a,0n,min,max);for(const x of values){const direct=op==="exact"?x===a:op==="below"?x<a:op==="above"?x>a:op==="atMost"?x<=a:x>=a;assert((lo<=x&&x<=hi)===direct,"template mismatch");stats.templates++}spans.push([lo,hi])}
      for(const b of values){const[lo,hi]=lower("between",a,b,min,max);for(const x of values){assert((lo<=x&&x<=hi)===(a<=x&&x<=b),"between mismatch");stats.templates++}spans.push([lo,hi])}}
    const unique=[...new Map(spans.map(s=>[s.join(":"),s])).values()];
    function visit(prefix){if(prefix.length){check(prefix,false,min,max);check(prefix,true,min,max)}if(prefix.length<depth)for(const span of unique)visit([...prefix,span])}
    visit([]);
  }
  exercise(-2n,2n,[-2n,-1n,0n,1n,2n],3);
  const min=-(1n<<63n),max=(1n<<63n)-1n;
  exercise(min,max,[min,min+1n,-1n,0n,1n,max-1n,max],2);
  for(const n of Object.values(stats.mutants))assert(n>0,"mutation control survived");
  return stats;
}
console.log(JSON.stringify(namedRangeReference()));
