// Bounded independent trace reference. Three payloads, every total callback table; no compiler, ownership, concurrency or unbounded effect claim.
function sumTraceModel(){
 const result={checks:0,active:0,inactive:0,mutants:{callInactive:0,duplicateActive:0,dropError:0,reverseOrder:0}};
 for(const family of ["Option","Result"]){
  const values=family==="Option"?["N","S0","S1","S2"]:["E0","E1","E2","S0","S1","S2"];
  const funcs=[];for(const a of values)for(const b of values)for(const c of values)funcs.push([a,b,c]);
  const active=v=>v[0]==="S";
  function bind(v,f,id,trace,mut){
   if(!active(v)){if(mut==="callInactive")trace.push(id+"0");return mut==="dropError"&&v[0]==="E"?"E0":v;}
   const k=Number(v[1]);trace.push(id+k);if(mut==="duplicateActive")trace.push(id+k);return f[k];
  }
  for(const f of funcs)for(const g of funcs)for(const start of values){
   const expectedTrace=[];let expected=start;
   if(active(start)){const i=Number(start[1]);expectedTrace.push("f"+i);expected=f[i];if(active(expected)){const j=Number(expected[1]);expectedTrace.push("g"+j);expected=g[j];}}
   const run=mut=>{let t=[];let v=bind(start,f,"f",t,mut);v=bind(v,g,"g",t,mut);if(mut==="reverseOrder")t.reverse();return [v,t.join(",")];};
   const actual=run("none");if(actual[0]!==expected||actual[1]!==expectedTrace.join(","))throw Error("trace mismatch");
   // Compare the grouped composition, including its callback receipt, not only payload.
   let t=[];let grouped=start;
   if(active(start)){const i=Number(start[1]);grouped=bind(bind("S"+i,f,"f",t,"none"),g,"g",t,"none");}
   if(grouped!==expected||t.join(",")!==expectedTrace.join(","))throw Error("grouped trace mismatch");
   result.checks++;if(expectedTrace.length)result.active++;else result.inactive++;
   for(const m of Object.keys(result.mutants)){const x=run(m);if(x[0]!==expected||x[1]!==expectedTrace.join(","))result.mutants[m]++;}
  }
 }
 if(Object.values(result.mutants).some(v=>v===0))throw Error("vacuous mutant");return result;
}
const result=sumTraceModel();
if(JSON.stringify(result)!==JSON.stringify({"checks":296320,"active":152256,"inactive":144064,"mutants":{"callInactive":217120,"duplicateActive":152256,"dropError":139968,"reverseOrder":79200}}))throw Error('coverage drift');
console.log('SUM_TRACE_REFERENCE_PASS '+JSON.stringify(result));
