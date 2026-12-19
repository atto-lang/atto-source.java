// Bounded independent reference; not implementation/JMM proof. Counts/caps scaled down.
function audit(){
 const modes=['safe','unbounded-history','wrap-elisions','unbounded-repeat','retain-live','duplicate-attachment','unbounded-attachments'];
 function history(mode){
  const cap=3,max=3,initial={h:[],elided:0,last:0},q=[initial],seen=new Set([JSON.stringify(initial)]);let edges=0;
  for(let i=0;i<q.length;i++){
   const s=q[i];for(const v of [0,1,2]){
    let h=s.h.map(r=>[...r]),e=s.elided;
    if(v<2&&h.length&&h.at(-1)[0]===v){h.at(-1)[1]=mode==='unbounded-repeat'?h.at(-1)[1]+1:Math.min(max,h.at(-1)[1]+1);}
    else {if(h.length>=cap){if(mode!=='unbounded-history')h.shift();e=mode==='wrap-elisions'?(e+1)%(max+1):Math.min(max,e+1);}h.push([v,1]);}
    const n={h,elided:e,last:v};edges++;
    if(h.length>cap||h.some(r=>r[1]>max)||e<s.elided)return {states:seen.size,edges,witness:{before:s,action:v,after:n}};
    const k=JSON.stringify(n);if(!seen.has(k)){seen.add(k);q.push(n);}
   }
  }
  return {states:seen.size,edges,witness:null};
 }
 function attachment(mode){
  const max=2,initial={current:[0,0,0],snapshots:[],elided:0},q=[initial],seen=new Set([JSON.stringify(initial)]);let edges=0;
  for(let i=0;i<q.length;i++){
   const s=q[i];
   for(let id=0;id<3;id++)for(const action of ['mutate','attach']){
    let n=JSON.parse(JSON.stringify(s));
    if(action==='mutate'){
     n.current[id]=(n.current[id]+1)%3;
     if(mode==='retain-live')for(const r of n.snapshots)if(r.id===id)r.value=n.current[id];
    }else if(n.snapshots.some(r=>r.id===id)){
     if(mode==='duplicate-attachment')n.snapshots.push({id,value:n.current[id],atAttach:n.current[id]});
    }else if(n.snapshots.length<max||mode==='unbounded-attachments')n.snapshots.push({id,value:n.current[id],atAttach:n.current[id]});
    else n.elided=Math.min(3,n.elided+1);
    edges++;
    if(n.snapshots.length>max||new Set(n.snapshots.map(r=>r.id)).size!==n.snapshots.length||n.snapshots.some(r=>r.value!==r.atAttach)||n.elided<s.elided)return {states:seen.size,edges,witness:{before:s,action,id,after:n}};
    const k=JSON.stringify(n);if(!seen.has(k)){seen.add(k);q.push(n);}
   }
  }
  return {states:seen.size,edges,witness:null};
 }
 const baseline={history:history('safe'),attachment:attachment('safe')};
 if(baseline.history.witness||baseline.attachment.witness)throw Error('baseline failed');
 const mutants=modes.slice(1).map(mode=>({mode,...(['unbounded-history','wrap-elisions','unbounded-repeat'].includes(mode)?history(mode):attachment(mode))}));
 if(mutants.some(m=>!m.witness))throw Error('mutation survived');
 return {baseline,mutants};
}
const result = audit();
console.log(JSON.stringify(result));
console.log('ATTO_ASYNC_TRACE_REFERENCE_PASS mutants=6');
