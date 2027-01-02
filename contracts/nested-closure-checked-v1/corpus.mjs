// Shared differential corpus for restricted scalar closures; no general
// callable ABI, allocation, or backend capability claim. Decimal strings
// preserve full signed i64 values without JSON numeric rounding.
// Direct profiles and factory profile implement the same recurrence x:=op(x,c)
// for a fixed copied scalar c. Induction on nesting depth gives equivalence
// when both source variants admit the shape and check every intermediate.
// Backend admission and execution remain independent qualification obligations.
export function nestedCases(){
 const min=-(1n<<63n),max=(1n<<63n)-1n,edge=[min,min+1n,-3037000500n,-2n,-1n,0n,1n,2n,3037000500n,max-1n,max];
 const rows=[];for(let i=0;i<edge.length;i++)for(let j=0;j<edge.length;j++)for(const op of ["add","sub","mul"])for(let depth=1;depth<=4;depth++){
   const x=edge[i],capture=edge[j];let acc=x,outcome="value";
   for(let k=0;k<depth;k++){acc=op==="add"?acc+capture:op==="sub"?acc-capture:acc*capture;if(acc<min||acc>max){outcome="trap";break}}
   rows.push({id:`${i}-${j}-${op}-${depth}`,x:String(x),capture:String(capture),op,depth,expected:outcome==="trap"?{outcome}:{outcome,value:String(acc)}});
 }
 return rows;
}
export function sourceFor(row,profile){
 const op={add:"+",sub:"-",mul:"*"}[row.op];if(!op||!Number.isInteger(row.depth)||row.depth<1||row.depth>4||!/^[-]?[0-9]+$/.test(row.x)||!/^[-]?[0-9]+$/.test(row.capture))throw Error("invalid corpus row");
 let term=row.x;for(let k=0;k<row.depth;k++)term=`f(${term})`;
 if(profile==="factory")return `fnc make_closure(int offset):fnc(int)->int{return |x|:int -> x${op}offset;} pub fnc main():int{val f=make_closure(${row.capture});return ${term};}`;
 if(profile==="direct-angle"||profile==="direct-bullet"){const prefix=profile==="direct-angle"?"<int>":"int •";return `pub fnc main():int{const offset = ${row.capture}; const f = ${prefix} |int x| -> x${op}offset; return ${term};}`;}
 throw Error("unknown source profile");
}
export async function qualifyJs(compile,instantiate){
 let cases=0,values=0,traps=0,invocations=0;
 for(const row of nestedCases())for(const profile of ["direct-angle","direct-bullet"]){
   const source=sourceFor(row,profile),code=compile(source);
   if(code!==compile(source))throw Error("nondeterministic "+row.id);
   const main=await instantiate(code);
   for(let i=0;i<2;i++){
     let actual;try{const value=main();if(typeof value!=="bigint")throw Error("non-i64 result");actual={outcome:"value",value:String(value)}}catch(e){if(!(e instanceof RangeError)||!String(e).includes("E_OVERFLOW"))throw e;actual={outcome:"trap"}}
     if(JSON.stringify(actual)!==JSON.stringify(row.expected))throw Error(JSON.stringify({row,profile,actual}));
     invocations++;
   }
   cases++;if(row.expected.outcome==="trap")traps++;else values++;
 }
 if(cases!==2904||values!==1622||traps!==1282||invocations!==5808)throw Error("incomplete matrix");
 return {cases,values,traps,invocations};
}
