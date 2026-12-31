// Research prototype; NOT normative or guest evidence.
// Perceus: Garbage Free Reference Counting with Reuse (PLDI 2021), https://doi.org/10.1145/3453483.3454032
// Legacy oreslang-source.java#1856 handles message scratch and loan epochs. This prototype compares functional updates with uniqueness-gated buffer reuse, not actor scratch allocation, GC certification or Java lowering.
// Run: node research/2026-12/unique-buffer-reuse.mjs
function test(){
 const assert=(v,m)=>{if(!v)throw Error(m)};
 function update(buf,owners,loans,index,value){
  if(!Number.isInteger(owners)||owners<1||!Number.isInteger(loans)||loans<0||!Number.isInteger(index)||index<0||index>=buf.length)throw Error("bad ownership/index");
  const reuse=owners===1&&loans===0;const out=reuse?buf:buf.slice();out[index]=value;return {out,reuse};
 }
 let cases=0;for(let len=1;len<=5;len++)for(let owners=1;owners<=3;owners++)for(let loans=0;loans<=2;loans++)for(let index=0;index<len;index++)for(let val=-1;val<=1;val++){
  const orig=Array.from({length:len},(_,i)=>i),snapshot=orig.slice(),expected=snapshot.map((v,i)=>i===index?val:v);const {out,reuse}=update(orig,owners,loans,index,val);
  assert(JSON.stringify(out)===JSON.stringify(expected),"functional result");
  assert((out===orig)===reuse,"identity reuse");assert(reuse===(owners===1&&loans===0),"reuse gate");
  if(!reuse)assert(JSON.stringify(orig)===JSON.stringify(snapshot),"observer preserved");cases++;
 }
 let rejected=false;try{update([1],0,0,0,2)}catch{rejected=true}assert(rejected,"invalid ownership");
 return {cases,scope:"flat scalar buffers; owner/loan counts supplied by trusted model; no runtime integration"};
}
console.log(JSON.stringify(test()));
