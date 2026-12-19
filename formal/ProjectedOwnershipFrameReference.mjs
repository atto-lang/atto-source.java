// Closed reference model for issue #134. Two disjoint scalar slots, one owner,
// a root loan counter, and one optional exclusive loan. Not compiler refinement.
// Copy reads observe a value; moves atomically clear the slot; replacement
// creates one fresh owner. Rejected operations return the original state.
function step(s, op) {
  const [a,b,loans,exclusive] = s;
  const slots = [a,b], [kind,i] = op;
  if (kind === "borrow") return exclusive ? s : [a,b,loans+1,exclusive];
  if (kind === "release") return loans ? [a,b,loans-1,exclusive] : s;
  if (kind === "exclusive") return loans || exclusive ? s : [a,b,0,1];
  if (kind === "endExclusive") return exclusive ? [a,b,0,0] : s;
  if (kind === "read") return s;
  if (loans || exclusive || (kind === "move" && !slots[i])) return s;
  slots[i] = kind === "move" ? 0 : 1;
  return [...slots,loans,exclusive];
}
function oracle(s, op) {
  const [a,b,n,x]=s, [k,i]=op;
  if (k==="read") return s;
  if (k==="borrow") return x ? s : [a,b,n+1,x];
  if (k==="release") return n>0 ? [a,b,n-1,x] : s;
  if (k==="exclusive") return n===0 && x===0 ? [a,b,0,1] : s;
  if (k==="endExclusive") return x===1 ? [a,b,0,0] : s;
  if (n!==0||x!==0) return s;
  if (k==="move") return i===0 ? [0,b,n,x] : [a,0,n,x];
  return i===0 ? [1,b,n,x] : [a,1,n,x];
}
const ops=[["borrow"],["release"],["exclusive"],["endExclusive"],
  ...[0,1].flatMap(i=>[["read",i],["move",i],["replace",i]])];
const eq=(a,b)=>a.every((v,i)=>v===b[i]);
let states=0,transitions=0,acceptedMoves=0,rejectedMoves=0,readFrames=0;
const mutants={retainMovedSlot:0,ignoreLoan:0,clearSibling:0,exclusiveOverlap:0};
for(const a of [0,1])for(const b of [0,1])for(let n=0;n<=3;n++)for(const x of [0,1]){
  if(n&&x)continue;
  const s=[a,b,n,x];states++;
  for(const op of ops){
    const [k,i]=op, t=step(s,op), want=oracle(s,op);transitions++;
    if(!eq(t,want)||t[2]<0||(t[2]&&t[3]))throw Error("transition or loan invariant");
    if(k==="read"){
      if(!eq(t,s))throw Error("read changed ownership");
      readFrames++;
    }
    if(k==="move"){
      const allowed=!n&&!x&&s[i]===1;
      if(allowed){
        acceptedMoves++;
        if(t[i]!==0||t[1-i]!==s[1-i]||t[0]+t[1]!==a+b-1)throw Error("move frame");
        if(!eq(step(t,op),t))throw Error("double move");
        if(!eq(s,want))mutants.retainMovedSlot++;
        const wrong=[...t];wrong[1-i]=0;
        if(!eq(wrong,want))mutants.clearSibling++;
      }else{
        rejectedMoves++;
        if(!eq(t,s))throw Error("rejection not atomic");
        if((n||x)&&s[i]){
          const wrong=[...s];wrong[i]=0;
          if(!eq(wrong,want))mutants.ignoreLoan++;
        }
      }
    }
    if(k==="exclusive"&&n){
      if(!eq([a,b,n,1],want))mutants.exclusiveOverlap++;
    }
  }
}
if(states!==20||transitions!==200||acceptedMoves!==4||rejectedMoves!==36||
   readFrames!==40||Object.values(mutants).some(n=>n===0))throw Error("coverage");
console.log(JSON.stringify({states,transitions,acceptedMoves,rejectedMoves,readFrames,mutants}));
