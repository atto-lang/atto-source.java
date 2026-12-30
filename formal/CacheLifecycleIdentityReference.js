// Finite abstract two-profile cache identity model; no ABI, actual compiler or concurrency claim.
function verify(){
 const snapshots=[0,1,2,3], ops=[...Array.from({length:2},(_,p)=>snapshots.map(mask=>({p,mask}))).flat(),{p:0,mask:-1},{p:1,mask:-1},{p:2,mask:0}];
 const mutants=["retainRemoved","reuseAcrossProfiles","failedEvicts","clearOne"], witnesses=Object.fromEntries(mutants.map(m=>[m,0]));
 function actual(s,op,m){
  let n={slots:s.slots.map(x=>x.slice()),next:s.next};
  if(op.p===2){n.slots[0]=[0,0];if(m!=="clearOne")n.slots[1]=[0,0];return n}
  if(op.mask<0){if(m==="failedEvicts")n.slots[op.p]=[0,0];return n}
  for(let i=0;i<2;i++)if(op.mask&(1<<i)){if(!n.slots[op.p][i])n.slots[op.p][i]=(m==="reuseAcrossProfiles"&&n.slots[1-op.p][i])||n.next++}else if(m!=="retainRemoved")n.slots[op.p][i]=0;
  return n;
 }
 function oracle(log){
  let entries=new Map(),next=1;
  for(const {p,mask} of log){
   if(p===2){entries.clear();continue}if(mask<0)continue;
   for(let i=0;i<2;i++){let k=p*2+i;if(!(mask&(1<<i)))entries.delete(k);else if(!entries.has(k))entries.set(k,next++);}
  }
  return {slots:[[entries.get(0)||0,entries.get(1)||0],[entries.get(2)||0,entries.get(3)||0]],next};
 }
 let checks=0,failed=0,clears=0;
 const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
 function visit(s,log,depth){
  if(!depth)return;
  for(const op of ops){let history=[...log,op],expected=oracle(history),got=actual(s,op,"");if(!eq(got,expected))throw Error("identity mismatch");let ids=got.slots.flat().filter(Boolean);if(new Set(ids).size!==ids.length)throw Error("duplicate identity");checks++;if(op.mask<0)failed++;if(op.p===2)clears++;for(let m of mutants)if(!eq(actual(s,op,m),expected))witnesses[m]++;visit(got,history,depth-1);}
 }
 visit({slots:[[0,0],[0,0]],next:1},[],5);if(Object.values(witnesses).some(n=>!n))throw Error("vacuous");return {checks,failed,clears,witnesses};
}
const stats=verify();
if(JSON.stringify(stats)!==JSON.stringify({"checks":177155,"failed":32210,"clears":16105,"witnesses":{"retainRemoved":40740,"reuseAcrossProfiles":26128,"failedEvicts":17460,"clearOne":8730}}))throw Error('coverage drift');
console.log('CACHE_LIFECYCLE_REFERENCE_PASS '+JSON.stringify(stats));
