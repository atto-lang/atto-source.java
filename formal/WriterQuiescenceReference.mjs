// Serialized bounded writer protocol; not JMM or compiler refinement.
function explore(mode){
 const cap=2,limit=4,initial={h:0,t:0,closed:false,slots:[null,null],receipts:[],guards:[]};
 const q=[{s:initial,path:[]}],seen=new Set([JSON.stringify(initial)]);let edges=0,pending=0,drained=0,denied=0;
 for(let i=0;i<q.length;i++){
  const {s,path}=q[i];const actions=[["close"],["reserve"]];
  for(let k=0;k<=limit;k++)for(const op of ["begin","revoke","finish","abandon"])actions.push([op,k]);
  actions.push(["revoke",s.h,"foreign"],["drain"]);
  if(s.slots.some(x=>x?.pending))pending++;
  if(s.closed&&s.h===s.t)drained++;
  for(const a of actions){
   edges++;const n=JSON.parse(JSON.stringify(s));let [op,k,foreign]=a;let accepted=false;
   const x=k===undefined?null:n.slots[k%cap],exact=x&&x.k===k&&!foreign;
   if(op==="close"){n.closed=true;accepted=true;}
   if(op==="reserve"&&!n.closed&&n.t<limit&&n.t-n.h<cap){n.slots[n.t%cap]={k:n.t,p:"R",pending:false};n.guards[n.t]="R";n.t++;accepted=true;}
   if(op==="begin"&&exact&&x.p==="R"&&n.guards[k]==="R"){x.p="W";n.guards[k]="W";accepted=true;}
   if(op==="revoke"&&(exact||mode==="foreign-revoke"&&x&&x.k===k)){
    if(x.p==="R"){x.p="C";accepted=true;}
    if(x.p==="W"){if(mode==="early-reclaim"){x.p="C";}else{x.pending=true;}accepted=true;}
   }
   if((op==="finish"||op==="abandon")&&exact&&x.p==="W"&&n.guards[k]==="W"){
    x.p=op==="finish"&&(!x.pending||mode==="ignore-revocation")?"D":"C";
    if(mode!=="retain-pending")x.pending=false;
    n.guards[k]="X";accepted=true;
   }
   if(op==="drain"&&n.h<n.t){
    const z=n.slots[n.h%cap];if(z&&(z.p==="D"||z.p==="C")){n.receipts.push({k:z.k,p:z.p});n.slots[n.h%cap]=null;n.h++;accepted=true;}
   }
   if(!accepted)denied++;
   const live=n.slots.filter(Boolean).sort((a,b)=>a.k-b.k);
   const ok=n.h<=n.t&&n.t<=limit&&n.t-n.h<=cap&&live.length===n.t-n.h&&live.every((z,j)=>z.k===n.h+j&&(!z.pending||z.p==="W")&&(z.p==="W")===(n.guards[z.k]==="W"))&&n.receipts.length===n.h&&n.receipts.every((z,j)=>z.k===j&&n.guards[z.k]!=="W")&&(!foreign||!accepted)&&(!(op==="finish"&&accepted&&s.slots[k%cap].pending)||n.slots[k%cap].p==="C");
   if(!ok)return {mode,states:seen.size,edges,witness:[...path,a]};
   const key=JSON.stringify(n);if(!seen.has(key)){seen.add(key);q.push({s:n,path:[...path,a]});}
  }
 }
 return {mode,states:seen.size,edges,pending,drained,denied,witness:null};
}
const good=explore("correct"),bad=["foreign-revoke","early-reclaim","ignore-revocation","retain-pending"].map(explore);
if(good.witness||!good.pending||!good.drained||bad.some(x=>!x.witness))throw Error("writer reference failed");
console.log(JSON.stringify({good,bad}));
console.log("ATTO_WRITER_QUIESCENCE_REFERENCE_PASS mutants=4");
