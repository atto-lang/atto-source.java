// Bounded reference model of owned replay append, not compiler or allocator proof.
function verify(){
 const modes=['guarded','consume-on-success','reject-mutates','ignore-generation','implicit-ack','allow-reuse'];
 function explore(mode){
  let q=[],seen=new Set(),edges=0,reach=new Set();
  const enqueue=(s,t)=>{const k=JSON.stringify(s);if(!seen.has(k)){seen.add(k);q.push({s,t})}};
  for(const cap of [1,2])for(const p of [[0,255],[0,256],[-1,255],[255,255]])enqueue({cap,p,live:[true,true],next:0,sent:0,ack:0,floor:0,ring:[],reference:[]},[]);
  const fail=(t,why,s,n)=>({mode,states:seen.size,edges,witness:{trace:t,why,before:s,after:n}});
  for(let i=0;i<q.length;i++){
   const {s,t}=q[i];
   for(let id=0;id<2;id++)for(const g of [1,2]){
    const n=JSON.parse(JSON.stringify(s)),action=`append h${id} gen=${g}`;
    if(!s.live[id]&&mode!=='allow-reuse'){reach.add('moved-rejected');continue}
    const outcome=g!==1&&mode!=='ignore-generation'?'stale':s.next===4?'exhausted':s.next-s.ack>=s.cap?'backpressure':s.p[id]<0||s.p[id]>255?'invalid':'ok';
    if(mode!=='consume-on-success'||outcome==='ok')n.live[id]=false;
    if(outcome==='ok'){
     n.ring[s.next%s.cap]=s.p[id];n.next++;n.floor=Math.max(0,n.next-n.cap);n.reference.push(s.p[id]);if(mode==='implicit-ack')n.ack=n.next;
    }else if(mode==='reject-mutates')n.next++;
    edges++;const tt=[...t,action+' -> '+outcome];
    if(!s.live[id])return fail(tt,'moved identity reused',s,n);
    if(n.live[id])return fail(tt,'owned argument not consumed on return',s,n);
    if(g!==1&&outcome==='ok')return fail(tt,'stale generation admitted',s,n);
    if(outcome!=='ok'&&JSON.stringify([n.next,n.sent,n.ack,n.floor,n.ring])!==JSON.stringify([s.next,s.sent,s.ack,s.floor,s.ring]))return fail(tt,'rejected append mutated window',s,n);
    if(n.ack!==s.ack)return fail(tt,'append manufactured ACK',s,n);
    reach.add(outcome);enqueue(n,tt);
   }
   for(const kind of ['sent','ack'])for(let end=0;end<=4;end++){
    const n=JSON.parse(JSON.stringify(s)),limit=kind==='sent'?s.next:s.sent;
    if(end>=s[kind]&&end<=limit)n[kind]=end;
    edges++;enqueue(n,[...t,`${kind} ${end}`]);
   }
   if(!(0<=s.floor&&s.floor<=s.ack&&s.ack<=s.sent&&s.sent<=s.next&&s.next-s.floor<=s.cap&&s.next-s.ack<=s.cap))return fail(t,'window bounds',s,s);
   for(let offset=s.floor;offset<s.next;offset++)if(s.ring[offset%s.cap]!==s.reference[offset])return fail(t,'retained byte mismatch',s,s);
  }
  return {mode,states:seen.size,edges,reach:[...reach],witness:null};
 }
 const results=modes.map(explore);
 if(results[0].witness||!['moved-rejected','stale','backpressure','invalid','ok'].every(x=>results[0].reach.includes(x))||results.slice(1).some(r=>!r.witness))throw Error('reference/mutation failure');
 return results;
}
console.log(JSON.stringify(verify()));
console.log('ATTO_REPLAY_AFFINE_APPEND_REFERENCE_PASS mutants=5');
