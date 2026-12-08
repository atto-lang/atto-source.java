// Abstract generation lifecycle for #524; assumes serialized transitions and equality of abstract ABI identities.
// Not a proof of parser admission, hash identity, Java memory ordering, native execution, or production runtime.
function verifyGenerationLifecycle(){
 const assert=(x,m)=>{if(!x)throw new Error(m)};
 const configs=[[0,0],[0,1],[0,0,1],[0,1,0],[1,1,1]];
 const results=[];
 for(const abi of configs){
  const n=abi.length, start={active:-1,pinned:-1,slots:abi.map(()=>["new",0])};
  const actions=Array.from({length:n},(_,i)=>["stage","activate","birth","release","retire"].map(op=>[op,i])).flat();
  const key=JSON.stringify;
  function step(s,[op,i]){
   const [phase,leases]=s.slots[i];
   const t={active:s.active,pinned:s.pinned,slots:s.slots.map(x=>x.slice())};
   if(op==="stage"&&phase==="new")t.slots[i]=["staged",0];
   else if(op==="activate"&&phase==="staged"&&(s.pinned===-1||s.pinned===abi[i])){
    if(s.active>=0)t.slots[s.active][0]="draining";
    t.active=i;t.pinned=abi[i];t.slots[i]=["active",0];
   }else if(op==="birth"&&phase==="active"&&s.active===i&&leases<2)t.slots[i][1]++;
   else if(op==="release"&&["active","draining"].includes(phase)&&leases>0)t.slots[i][1]--;
   else if(op==="retire"&&phase==="draining"&&leases===0)t.slots[i][0]="retired";
   else return null;
   return t;
  }
  function permitted(s){
   const a=new Set();
   for(let i=0;i<n;i++){
    const [p,l]=s.slots[i];
    if(p==="new")a.add(key(["stage",i]));
    if(p==="staged"&&(s.active<0||abi[s.active]===abi[i]))a.add(key(["activate",i]));
    if(i===s.active&&l<2)a.add(key(["birth",i]));
    if(l>0)a.add(key(["release",i]));
    if(p==="draining"&&!l)a.add(key(["retire",i]));
   }
   return a;
  }
  const states=[start],seen=new Set([key(start)]);
  let transitions=0,admitted=0,compatibleSwitches=0,incompatibleDenials=0,drainingDenials=0,liveRetireDenials=0,retirements=0;
  for(let j=0;j<states.length;j++){
   const s=states[j],allowed=permitted(s);
   assert(s.slots.filter(x=>x[0]==="active").length===Number(s.active>=0),"unique active");
   assert(s.active<0?s.pinned===-1:s.slots[s.active][0]==="active"&&abi[s.active]===s.pinned,"route ABI");
   for(let i=0;i<n;i++){const [p,l]=s.slots[i];assert(l>=0&&l<=2&&(["active","draining"].includes(p)||l===0),"lease state");if(["active","draining","retired"].includes(p))assert(abi[i]===s.pinned,"generation ABI");}
   for(const c of actions){
    transitions++;
    const [op,i]=c,[p,l]=s.slots[i],t=step(s,c);
    assert(!!t===allowed.has(key(c)),"independent admission oracle");
    if(!t){
     if(op==="activate"&&p==="staged"&&s.active>=0&&abi[i]!==s.pinned)incompatibleDenials++;
     if(op==="birth"&&p==="draining")drainingDenials++;
     if(op==="retire"&&p==="draining"&&l>0)liveRetireDenials++;
     continue;
    }
    admitted++;
    if(s.pinned!==-1)assert(t.pinned===s.pinned,"ABI pin changes");
    if(op==="activate"&&s.active>=0){compatibleSwitches++;assert(t.slots[s.active][0]==="draining"&&t.slots[s.active][1]===s.slots[s.active][1],"old lease retention");}
    if(op==="retire"){retirements++;assert(l===0&&t.active===s.active,"retire preconditions");}
    if(op==="birth"||op==="release")assert(t.active===s.active&&t.slots[i][1]===l+(op==="birth"?1:-1),"lease accounting");
    for(let k=0;k<n;k++)if(s.slots[k][0]==="retired")assert(key(t.slots[k])===key(s.slots[k]),"retired slot revived");
    const id=key(t);if(!seen.has(id)){seen.add(id);states.push(t)}
   }
  }
  assert(admitted>0,"nonvacuity");
  if(new Set(abi).size>1)assert(incompatibleDenials>0,"incompatible denial nonvacuity");
  if(new Set(abi).size<n)assert(compatibleSwitches&&drainingDenials&&liveRetireDenials&&retirements,"drain nonvacuity");
  results.push({abi,states:seen.size,commands:actions.length,transitions,admitted,denied:transitions-admitted,compatibleSwitches,incompatibleDenials,drainingDenials,liveRetireDenials,retirements});
 }
 return results;
}
for (const r of verifyGenerationLifecycle()) console.log(JSON.stringify(r));
console.log('ACTOR_GENERATION_ABI_LIFECYCLE_PASS');
