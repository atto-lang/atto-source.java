// Finite abstract completion-state mutation controls; no runtime refinement claim.
function verifyCompletionMutationControls(){
 const table=[[1,0,0,0,0],[1,2,1,1,5],[2,2,3,4,5],[3,3,3,3,3],[4,4,4,4,4],[5,5,5,5,5]];
 const mutants=["restartTerminal","skipRunning","crossSlot","rewriteFailure"];
 const counts=Object.fromEntries(mutants.map(m=>[m,0]));
 let checks=0;
 function reference(s,i,a){const n=s.slice();const x=s[i];if(x===0&&a===0)n[i]=1;else if(x===1&&a===1)n[i]=2;else if(x===2&&a===2)n[i]=3;else if(x===2&&a===3)n[i]=4;else if((x===1||x===2)&&a===4)n[i]=5;return n}
 function apply(s,i,a,m){const n=s.slice();n[i]=table[s[i]][a];if(m==="restartTerminal"&&s[i]>=3&&a===0)n[i]=1;if(m==="skipRunning"&&s[i]===1&&a===2)n[i]=3;if(m==="crossSlot"&&s[i]===2&&a===2)n[(i+1)%3]=3;if(m==="rewriteFailure"&&s[i]===4&&a===2)n[i]=3;return n}
 const eq=(a,b)=>a.every((x,i)=>x===b[i]);
 for(let x=0;x<6;x++)for(let y=0;y<6;y++)for(let z=0;z<6;z++)for(let i=0;i<3;i++)for(let a=0;a<5;a++){const s=[x,y,z],r=reference(s,i,a);if(!eq(r,apply(s,i,a,"")))throw Error("reference mismatch");checks++;for(const m of mutants)if(!eq(r,apply(s,i,a,m)))counts[m]++}
 if(checks!==3240||Object.values(counts).some(x=>x===0))throw Error("incomplete controls");
 return {checks,mutants:counts};
}
console.log(JSON.stringify(verifyCompletionMutationControls()));
