// Reduced-domain ordered interval partition reference; not actual guest execution.
function verifyNamedPartitions(){
 const min=-2n,max=2n;
 function admission(spans,fallback,mutant){
   if(spans.some(([a,b])=>a<min||b>max||a>b))return false;
   let sorted=[...spans].sort((a,b)=>a[0]<b[0]?-1:a[0]>b[0]?1:0),front=min,gap=false,last=null;
   for(const [a,b] of sorted){
     if(last!==null&&(mutant==="overlap"?a<last:a<=last))return false;
     if(a>front+(mutant==="gap"?1n:0n))gap=true;
     front=b+1n;last=b;
   }
   if(front<=max)gap=true;
   return fallback?(mutant==="wildcard"||gap):!gap;
 }
 function select(spans,fallback,x,mutant){
   let count=spans.length+(fallback?1:0);
   for(let i=0;i<count-1;i++){const [a,b]=spans[i];if(x>=a&&(mutant==="exclusive"?x<b:x<=b))return i;}
   return count-1;
 }
 function check(spans,fallback,mutant){
   let expected=true,missing=false,choices=[];
   for(let x=min;x<=max;x++){
     let matches=[];spans.forEach(([a,b],i)=>{if(a<=x&&x<=b)matches.push(i);});
     if(matches.length>1)expected=false;
     if(!matches.length)missing=true;
     choices.push(matches[0]??spans.length);
   }
   expected=expected&&(fallback===missing)&&spans.every(([a,b])=>a>=min&&b<=max&&a<=b);
   const actual=admission(spans,fallback,mutant);
   if(actual!==expected)throw Error("admission mismatch");
   if(actual)for(let x=min;x<=max;x++)if(select(spans,fallback,x,mutant)!==choices[Number(x-min)])throw Error("selection mismatch");
   return actual;
 }
 let pool=[];for(let a=min;a<=max;a++)for(let b=min;b<=max;b++)pool.push([a,b]);
 let cases=0,accepted=0,selectionChecks=0,detected=new Set();
 function visit(spans){
   if(spans.length)for(const fallback of [false,true]){
     if(check(spans,fallback,"")){accepted++;selectionChecks+=5;}cases++;
     for(const mutant of ["overlap","gap","wildcard","exclusive"])if(!detected.has(mutant))try{check(spans,fallback,mutant);}catch(e){detected.add(mutant);}
   }
   if(spans.length<4)for(const s of pool)visit([...spans,s]);
 }
 visit([]);
 if(detected.size!==4)throw Error("mutation controls incomplete");
 return {cases,accepted,rejected:cases-accepted,selectionChecks,mutants:[...detected].sort()};
}
console.log(JSON.stringify(verifyNamedPartitions()));
