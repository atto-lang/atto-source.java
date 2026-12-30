// Closed reachable state reference, three disjoint slots, max two shared root loans.
// Ordinary-owner read policy; excludes access through exclusive loan and real identity/destruction.
function verify(){
 const N=3,MAX=2,ALL=(1<<N)-1;
 const ops=[["borrow"],["release"],["exclusive"],["endExclusive"],...[0,1,2].flatMap(i=>[["read",i],["move",i],["fill",i]])];
 const key=s=>s.join(",");
 function transition(s,op,mut="none"){
  const [mask,n,x]=s,[k,i]=op,bit=1<<(i??0);
  let next=s,ok=false;
  if(k==="borrow"&&!x&&n<MAX){ok=true;next=[mask,n+1,x];}
  else if(k==="release"&&n){ok=true;next=[mask,n-1,x];}
  else if(k==="exclusive"&&!x&&(!n||mut==="overlap")){ok=true;next=[mask,n,1];}
  else if(k==="endExclusive"&&x){ok=true;next=[mask,n,0];}
  else if(k==="read"&&(!x||mut==="readExclusive")&&((mask&bit)||mut==="readEmpty"))ok=true;
  else if(k==="move"&&(!n&&!x||mut==="moveLoan")&&(mask&bit)){ok=true;next=[mut==="retain"?mask:mut==="sibling"?0:mask&~bit,n,x];}
  else if(k==="fill"&&!n&&!x&&!(mask&bit)){ok=true;next=[mask|bit,n,x];}
  return [ok,next];
 }
 function oracle(s,op){
  const [mask,n,x]=s,[k,i]=op;const occupied=Array.from({length:N},(_,j)=>Boolean(mask&(1<<j)));
  const free=n===0&&x===0;
  let allow=false,delta=0,exclusive=x;
  switch(k){
   case "borrow":allow=x===0&&n<MAX;delta=1;break;
   case "release":allow=n>0;delta=-1;break;
   case "exclusive":allow=free;exclusive=1;break;
   case "endExclusive":allow=x===1;exclusive=0;break;
   case "read":allow=occupied[i]&&x===0;break;
   case "move":allow=free&&occupied[i];if(allow)occupied[i]=false;break;
   case "fill":allow=free&&!occupied[i];if(allow)occupied[i]=true;break;
  }
  return allow?[true,[occupied.reduce((a,v,j)=>a+(v?1<<j:0),0),n+delta,exclusive]]:[false,s];
 }
 const eq=(a,b)=>a[0]===b[0]&&key(a[1])===key(b[1]);
 const seen=new Map(),queue=[[ALL,0,0]],mutants=Object.fromEntries(["overlap","readExclusive","readEmpty","moveLoan","retain","sibling"].map(k=>[k,0]));
 seen.set(key(queue[0]),queue[0]);let transitions=0,accepted=0,rejected=0,moves=0,reads=0;
 for(let q=0;q<queue.length;q++){
  const s=queue[q];
  for(const op of ops){
   const r=transition(s,op),want=oracle(s,op);transitions++;
   if(!eq(r,want))throw Error("oracle disagreement");
   const [ok,t]=r,[mask,n,x]=t;
   if(mask<0||mask>ALL||n<0||n>MAX||x<0||x>1||(n&&x))throw Error("not closed");
   if(!ok){rejected++;if(key(t)!==key(s))throw Error("non-atomic rejection");}else accepted++;
   if(ok&&op[0]==="move"){moves++;if((s[0]^mask)!==(1<<op[1])||transition(t,op)[0])throw Error("move frame");}
   if(ok&&op[0]==="read"){reads++;if(key(t)!==key(s))throw Error("read frame");}
   if(!seen.has(key(t))){seen.set(key(t),t);queue.push(t);}
   for(const m of Object.keys(mutants))if(!eq(transition(s,op,m),want))mutants[m]++;
  }
 }
 if(seen.size!==32||transitions!==416||Object.values(mutants).some(v=>v===0))throw Error("coverage");
 return {states:seen.size,transitions,accepted,rejected,moves,reads,mutants};
}
console.log(JSON.stringify(verify()));
