// Abstract checked i8 arithmetic, nested calls, ordered expansion; not an i64 compiler implementation proof.
function checkInline(){
 const ops=["add","sub","mul"],edge=[-128,-127,-1,0,1,126,127];
 const args=[[0,1],[1,0],[0,0],[1,1]];
 const checked=(op,a,b)=>{let x=op==="add"?a+b:op==="sub"?a-b:a*b;if(x<-128||x>127)throw "overflow";return x};
 const outcome=(f)=>{try{return "return:"+f()}catch(e){if(e==="overflow")return "trap";throw e}};
 let cases=0,returns=0,traps=0;const mutants={dropDead:0,swapArgs:0,reuseFirstCall:0};
 for(const first of ops)for(const last of ops)for(let ret=0;ret<3;ret++)for(const aa of args)for(const bb of args){
  // f0 computes checked op and returns one of its params or result.
  // f1 calls twice, then combines the two results; f2 calls f1 reversed.
  const f0=(a,b)=>[a,b,checked(first,a,b)][ret];
  const nested=(a,b)=>{let p=[b,a];return checked(last,f0(p[aa[0]],p[aa[1]]),f0(p[bb[0]],p[bb[1]]))};
  const flat=(a,b,mutant)=>{const cells=[a,b];let p=[1,0];
   function expand(indices){let u=p[indices[0]],v=p[indices[1]];if(mutant==="swapArgs")[u,v]=[v,u];
    let r=cells.length;
    cells.push(mutant==="dropDead"&&ret!==2?0:checked(first,cells[u],cells[v]));
    return [u,v,r][ret];
   }
   const x=expand(aa),y=mutant==="reuseFirstCall"?x:expand(bb);
   return checked(last,cells[x],cells[y]);
  };
  for(const a of edge)for(const b of edge){
   const expected=outcome(()=>nested(a,b));const got=outcome(()=>flat(a,b,""));
   if(got!==expected)throw Error("inline refinement");
   if(got==="trap")traps++;else returns++;
   for(const m of Object.keys(mutants))if(outcome(()=>flat(a,b,m))!==expected)mutants[m]++;
   cases++;
  }
 }
 if(Object.values(mutants).some(x=>!x))throw Error("surviving mutant");
 return {cases,returns,traps,mutants};
}
console.log(JSON.stringify(checkInline()));
