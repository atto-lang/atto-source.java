// Finite sampled signed i32 boundary/reference model; not compiler refinement.
function verifyPredicates(){
 const values=[-2147483648,-2147483647,-2,-1,0,1,2,2147483646,2147483647], ops=["<","<=",">",">=","eq","neq"];
 const test=(o,a,b)=>o==="<"?a<b:o==="<="?a<=b:o===">"?a>b:o===">="?a>=b:o==="eq"?a===b:a!==b;
 const flip={"<":">","<=":">=",">":"<",">=":"<=",eq:"eq",neq:"neq"}, neg={"<":">=","<=":">",">":"<=",">=":"<",eq:"neq",neq:"eq"};
 const predicates=[];for(const k of values)for(const o of ops)for(const swapped of [false,true])predicates.push({k,o,swapped});
 function refine([lo,hi],p,t,mut=""){const k=p.k;let o=p.swapped&&mut!=="noFlip"?flip[p.o]:p.o;if(!t)o=neg[o];let l=lo,h=hi;switch(o){case "<":h=Math.min(h,k-(mut==="strictTooFar"?2:1));break;case "<=":h=Math.min(h,k);break;case ">":l=Math.max(l,k+1);break;case ">=":l=Math.max(l,k);break;case "eq":l=Math.max(l,k);h=Math.min(h,k);break;case "neq":if(l===k)l++;if(h===k)h--;break;}return l<=h?[l,h]:[lo,hi]}
 function combine(range,p,q,and,truth,mut=""){const a=refine(range,p,truth,mut);if(and===truth)return refine(a,q,truth,mut);const b=refine(range,q,truth,mut);if(mut==="intersectAlternatives"){const l=Math.max(a[0],b[0]),h=Math.min(a[1],b[1]);return l<=h?[l,h]:range}return [Math.min(a[0],b[0]),Math.max(a[1],b[1])]}
 const evaluate=(p,x)=>p.swapped?test(p.o,p.k,x):test(p.o,x,p.k);
 let configs=0,witnesses=0;const mutants={noFlip:0,strictTooFar:0,intersectAlternatives:0};
 for(let i=0;i<values.length;i++)for(let j=i;j<values.length;j++){
  const range=[values[i],values[j]];
  for(const p of predicates)for(const q of predicates)for(const and of [false,true])for(const truth of [false,true]){
   const xs=values.slice(i,j+1).filter(x=>(and?(evaluate(p,x)&&evaluate(q,x)):(evaluate(p,x)||evaluate(q,x)))===truth);
   const a=combine(range,p,q,and,truth);if(a[0]<range[0]||a[1]>range[1]||a[0]>a[1]||xs.some(x=>x<a[0]||x>a[1]))throw Error("unsound reference");
   for(const m of Object.keys(mutants)){const b=combine(range,p,q,and,truth,m);if(xs.some(x=>x<b[0]||x>b[1]))mutants[m]++}
   configs++;witnesses+=xs.length;
  }
 }
 for(const m of Object.keys(mutants))if(!mutants[m])throw Error("surviving mutant "+m);
 return {configs,witnesses,mutants};
}
console.log(JSON.stringify(verifyPredicates()));
