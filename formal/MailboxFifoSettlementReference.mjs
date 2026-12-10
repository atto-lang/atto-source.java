// Bounded sequentially consistent reference of trusted unique-settlement Java mailbox.
// No JMM, thread termination, scheduler, or stale-ticket authority claim.
function explore(mode) {
  let states=0, edges=0, closePending=0, exhausted=0, drains=0;
  for (const cap of [1,2,3]) for (const start of [0,5]) {
    const end=8;
    const initial={head:start,tail:start,closed:false,slots:Array(cap).fill(null),receipts:[]};
    const queue=[{s:initial,path:[]}], seen=new Set([JSON.stringify(initial)]);
    const copy=s=>JSON.parse(JSON.stringify(s));
    for(let i=0;i<queue.length;i++){
      const {s,path}=queue[i]; states++;
      if(s.closed&&s.head<s.tail)closePending++;
      if(s.tail===end)exhausted++;
      if(s.closed&&s.head===s.tail)drains++;
      const actions=[];
      if(!s.closed&&s.tail<end&&s.tail-s.head<cap || mode==="admit-after-close"&&s.closed&&s.tail<end&&s.tail-s.head<cap)actions.push(["reserve"]);
      if(!s.closed)actions.push(["close"]);
      for(const slot of s.slots)if(slot&&slot.status==="reserved")for(const status of ["ready","cancelled"])actions.push(["settle",slot.ticket,status]);
      const headSlot=s.slots[s.head%cap];
      if(headSlot&&headSlot.ticket===s.head&&headSlot.status!=="reserved")actions.push(["consume",s.head]);
      if(mode==="skip-reserved"&&headSlot?.status==="reserved")for(const slot of s.slots)if(slot&&slot.status!=="reserved")actions.push(["consume",slot.ticket]);
      for(const action of actions){
        edges++;const n=copy(s);const [kind,ticket,status]=action;
        if(kind==="reserve"){n.slots[n.tail%cap]={ticket:n.tail,status:"reserved"};n.tail++;}
        if(kind==="close"){n.closed=true;if(mode==="discard-on-close")n.slots.fill(null);}
        if(kind==="settle")n.slots[ticket%cap].status=status;
        if(kind==="consume"){const slot=n.slots[ticket%cap];n.receipts.push({ticket,status:mode==="cancel-as-ready"?"ready":slot.status});n.slots[ticket%cap]=null;n.head++;}
        const live=n.slots.filter(Boolean).sort((a,b)=>a.ticket-b.ticket);
        const conservation=n.head>=start&&n.tail>=n.head&&n.tail<=end&&n.tail-n.head<=cap&&live.length===n.tail-n.head&&n.receipts.length===n.head-start;
        const ordered=live.every((v,j)=>v.ticket===n.head+j&&n.slots[v.ticket%cap]===v)&&n.receipts.every((v,j)=>v.ticket===start+j);
        const closure=!s.closed||n.tail===s.tail;
        const correctReceipt=kind!=="consume"||n.receipts.at(-1).status===s.slots[ticket%cap].status;
        if(!conservation||!ordered||!closure||!correctReceipt)return {mode,states,edges,witness:[...path,action]};
        const k=JSON.stringify(n);if(!seen.has(k)){seen.add(k);queue.push({s:n,path:[...path,action]});}
      }
    }
  }
  return {mode,states,edges,closePending,exhausted,drains,witness:null};
}
const good=explore("correct");
const bad=["admit-after-close","skip-reserved","discard-on-close","cancel-as-ready"].map(explore);
if(good.witness||!good.closePending||!good.exhausted||!good.drains||bad.some(x=>!x.witness))throw Error("mailbox reference failed");
console.log(JSON.stringify({good,bad}));
console.log("ATTO_MAILBOX_FIFO_REFERENCE_PASS mutants=4");
