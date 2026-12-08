// Bounded sequential lazy-slot reference; not compiler/runtime refinement.
// Retains the original differential model and adds logical slot growth, not physical allocation evidence.
function runReplayBounded(){
 const MAX=2147483647, DEPTH=5;
 const clone=x=>JSON.parse(JSON.stringify(x));
 const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
 const mutants=["partial-write","no-exhaustion","bad-wrap","implicit-ack","stale-send","stale-ack","stale-read","expired-read","invalid-read-size","skip-lazy-growth","duplicate-growth"];
 const payloads=[[],[0],[255],[0,255],[255,0],[0,256],[0,255,0],[0,0,0,0]];
 function implementation(s,a,m){
   const n=clone(s);const ret=r=>({n,r});
   if(a.kind==="append"){
     const k=a.bytes.length;
     if(a.g!==1)return ret("StaleGeneration");
     if(k<1||k>65536)return ret("InvalidChunkSize");
     if(m!=="no-exhaustion"&&n.next>MAX-k)return ret("OffsetExhausted");
     if(k>n.cap-(n.next-n.ack))return ret("Backpressure");
     for(let i=0;i<k;i++){
       const b=a.bytes[i];
       if(b<0||b>255)return ret("InvalidByte");
       if(m==="partial-write")n.ring[(n.next+i)%n.cap]=b;
     }
     for(let i=0;i<k;i++){
       const index=(n.next+i+(m==="bad-wrap"?1:0))%n.cap;
       if(index===n.ring.length){
         if(m==="skip-lazy-growth")continue;
         n.ring.push(a.bytes[i]);
         if(m==="duplicate-growth")n.ring.push(a.bytes[i]);
       }else{
         if(index>=n.ring.length)return ret("ModelSlotOutOfBounds");
         n.ring[index]=a.bytes[i];
       }
     }
     n.next+=k;if(n.next-n.floor>n.cap)n.floor=n.next-n.cap;
     if(m==="implicit-ack")n.ack=n.next;
     return ret(n.next);
   }
   if(a.kind==="sent"||a.kind==="ack"){
     const f=a.kind, upper=f==="sent"?n.next:n.sent;
     if((a.g!==1&&m!==(f==="sent"?"stale-send":"stale-ack"))||a.end<n[f]||a.end>upper)return ret(false);
     n[f]=a.end;return ret(true);
   }
   if(a.g!==1&&m!=="stale-read")return ret("StaleGeneration");
   if((a.max<1||a.max>65536)&&m!=="invalid-read-size")return ret("InvalidReadSize");
   if(a.offset<n.floor&&m!=="expired-read")return ret("ReplayWindowExpired");
   if(a.offset>n.next)return ret("OffsetNotProduced");
   const out=[];for(let i=0;i<Math.min(a.max,n.next-a.offset);i++)out.push(n.ring[(a.offset+i)%n.cap]);
   return ret(out);
 }
 function oracle(s,a){
   const n=clone(s),ret=r=>({n,r});
   if(a.kind==="append"){
     if(a.g!==1)return ret("StaleGeneration");
     const end=n.next+a.bytes.length;
     if(!a.bytes.length||a.bytes.length>65536)return ret("InvalidChunkSize");
     if(end>MAX)return ret("OffsetExhausted");
     if(end-n.ack>n.cap)return ret("Backpressure");
     if(a.bytes.some(b=>b<0||b>255))return ret("InvalidByte");
     n.log=n.log.concat(a.bytes).slice(-n.cap);n.next=end;n.floor=end-n.log.length;
     return ret(end);
   }
   if(a.kind==="sent"){
     if(a.g===1&&a.end>=n.sent&&a.end<=n.next){n.sent=a.end;return ret(true)}
     return ret(false);
   }
   if(a.kind==="ack"){
     if(a.g===1&&a.end>=n.ack&&a.end<=n.sent){n.ack=a.end;return ret(true)}
     return ret(false);
   }
   if(a.g!==1)return ret("StaleGeneration");
   if(a.max<=0||a.max>65536)return ret("InvalidReadSize");
   if(a.offset<n.floor)return ret("ReplayWindowExpired");
   if(a.offset>n.next)return ret("OffsetNotProduced");
   return ret(n.log.slice(a.offset-n.floor,a.offset-n.floor+a.max));
 }
 function equivalent(actual,expected){
   const {cap,floor,next,sent,ack,ring}=actual;
   if(!eq([cap,floor,next,sent,ack],[expected.cap,expected.floor,expected.next,expected.sent,expected.ack]))return false;
   if(!(0<=floor&&floor<=ack&&ack<=sent&&sent<=next&&next<=MAX&&next-floor<=cap&&next-ack<=cap))return false;
   if(ring.length!==Math.min(cap,next)||ring.some(b=>!Number.isInteger(b)||b<0||b>255))return false;
   const retained=[];for(let i=floor;i<next;i++)retained.push(ring[i%cap]);
   return eq(retained,expected.log);
 }
 function explore(m){
   const q=[],seen=new Set(),coverage=new Set();let transitions=0;
   function enqueue(s,o,trace){const k=JSON.stringify(s);if(!seen.has(k)){seen.add(k);q.push({s,o,trace})}}
   for(const cap of [1,2,3,4])for(const next of [0,MAX-2]){
     const log=next===0?[]:Array.from({length:cap},(_,i)=>i%2?255:0);
     const floor=next-log.length,ring=Array(log.length).fill(null);
     log.forEach((b,i)=>ring[(floor+i)%cap]=b);
     enqueue({cap,floor,next,sent:next,ack:next,ring},{cap,floor,next,sent:next,ack:next,log},[]);
   }
   for(let i=0;i<q.length;i++){
     const {s,o,trace}=q[i];if(trace.length===DEPTH)continue;
     const actions=[];
     for(const g of [1,2]){
       for(const bytes of payloads)actions.push({kind:"append",g,bytes});
       for(let end=s.floor-1;end<=s.next+1;end++){
         actions.push({kind:"sent",g,end},{kind:"ack",g,end});
         for(const max of [0,1,2,4,65537])actions.push({kind:"read",g,offset:end,max});
       }
     }
     for(const a of actions){
       const x=implementation(s,a,m),y=oracle(o,a);transitions++;
       coverage.add(`${a.kind}:${Array.isArray(y.r)?(y.r.length?"bytes":"empty"):typeof y.r==="number"?"ok":y.r}`);
       const rejection=a.kind==="append"&&typeof y.r==="string";
       if(!eq(x.r,y.r)||!equivalent(x.n,y.n)||(rejection&&!eq(x.n,s)))return {m,states:seen.size,transitions,witness:[...trace,a],actual:x,expected:y};
       enqueue(x.n,y.n,[...trace,a]);
     }
   }
   return {m,states:seen.size,transitions,coverage:[...coverage].sort()};
 }
 const good=explore("correct");
 if(good.witness)throw Error(JSON.stringify(good));
 const required=["append:InvalidChunkSize","append:OffsetExhausted","append:Backpressure","append:InvalidByte","append:StaleGeneration","append:ok","read:InvalidReadSize","read:OffsetNotProduced","read:ReplayWindowExpired","read:StaleGeneration","read:bytes","read:empty","sent:true","sent:false","ack:true","ack:false"];
 if(required.some(x=>!good.coverage.includes(x)))throw Error("vacuous coverage: "+JSON.stringify(good));
 const bad=mutants.map(explore);
 if(bad.some(x=>!x.witness))throw Error("surviving mutant: "+JSON.stringify(bad));
 return {states:good.states,transitions:good.transitions,coverage:good.coverage,mutants:bad.map(x=>({name:x.m,witness:x.witness,actual:x.actual.r,expected:x.expected.r}))};
}
const result = runReplayBounded();
console.log(JSON.stringify(result));
console.log(`ATTO_REPLAY_LAZY_SLOT_ORACLE_PASS states=${result.states} transitions=${result.transitions} mutants=${result.mutants.length}`);
