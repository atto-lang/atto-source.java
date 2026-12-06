// Candidate Java fixed-membership host profile: actual optional receipts and event sequences, no completion inference.
function check_java_history(h,limit=200000){
  const invalid=why=>({status:"INVALID",why}), integer=x=>Number.isSafeInteger(x)&&x>=0;
  const fields=(x,ks)=>x!==null&&typeof x==="object"&&!Array.isArray(x)&&Object.keys(x).length===ks.length&&ks.every(k=>Object.prototype.hasOwnProperty.call(x,k));
  if(!fields(h,["profile","channel_capacity","subscribers","operations"])||h.profile!=="java-reliable-outstanding-v1"||
    !integer(h.channel_capacity)||h.channel_capacity<1||h.channel_capacity>8||!Array.isArray(h.subscribers)||h.subscribers.length>4||
    !Array.isArray(h.operations)||h.operations.length<1||h.operations.length>12||!integer(limit)||limit<1||limit>1000000)return invalid("bounds or profile");
  if(h.subscribers.some(x=>typeof x!=="string"||!/^[a-z][a-z0-9_]{0,31}$/.test(x))||new Set(h.subscribers).size!==h.subscribers.length)return invalid("subscribers");
  const ids=new Set(),times=new Set(),ops=h.operations,receipt=["subscribers","accepted","dropped","coalesced","sequence"];
  for(const o of ops){
    if(!fields(o,["id","start","end","kind","arg","result"])||typeof o.id!=="string"||!o.id||o.id.length>64||ids.has(o.id)||
      !integer(o.start)||!integer(o.end)||o.start>=o.end||times.has(o.start)||times.has(o.end))return invalid("identity or interval");
    ids.add(o.id);times.add(o.start);times.add(o.end);
    if(o.kind==="publish"){
      if(!fields(o.arg,["value"])||typeof o.arg.value!=="string"||o.arg.value.length>128||!fields(o.result,["receipt"]))return invalid("publish shape");
      const r=o.result.receipt;if(r!==null&&(!fields(r,receipt)||receipt.some(k=>!integer(r[k]))))return invalid("raw receipt");
    }else if(o.kind==="read"){
      if(!fields(o.arg,["subscriber"])||!h.subscribers.includes(o.arg.subscriber)||!fields(o.result,["event"]))return invalid("read shape");
      const e=o.result.event;if(e!==null&&(!fields(e,["sequence","value"])||!integer(e.sequence)||typeof e.value!=="string"||e.value.length>128))return invalid("raw event");
    }else return invalid("unsupported operation");
  }
  const count=h.subscribers.length,bound=Math.max(h.channel_capacity+1,h.channel_capacity*2);
  const initial={seq:0,queues:h.subscribers.map(()=>[])};
  function apply(s,o){
    const n={seq:s.seq,queues:s.queues.map(q=>q.slice())};let expected,observed;
    if(o.kind==="publish"){
      const full=n.queues.some(q=>q.length===bound);
      expected=full?null:{subscribers:count,accepted:count,dropped:0,coalesced:0,sequence:++n.seq};
      if(!full)for(const q of n.queues)q.push({sequence:n.seq,value:o.arg.value});
      observed=o.result.receipt;
    }else{
      const q=n.queues[h.subscribers.indexOf(o.arg.subscriber)];
      expected=q.length?q.shift():null;observed=o.result.event;
    }
    return (expected===null?observed===null:observed!==null&&Object.keys(expected).every(k=>expected[k]===observed[k]))?n:null;
  }
  const prereq=ops.map(o=>ops.reduce((m,p,j)=>p.end<o.start?m|(1<<j):m,0)),all=(1<<ops.length)-1;
  let explored=0,exhausted=false;const seen=new Set();
  function dfs(s,mask,path){
    if(mask===all)return path;
    const k=mask+":"+JSON.stringify(s);
    if(seen.has(k))return null;
    if(explored>=limit){exhausted=true;return null;}
    explored++;seen.add(k);
    for(let i=0;i<ops.length;i++)if(!(mask&(1<<i))&&(mask&prereq[i])===prereq[i]){
      const n=apply(s,ops[i]);if(n){const p=dfs(n,mask|(1<<i),[...path,ops[i].id]);if(p)return p;}
      if(exhausted)return null;
    }
    return null;
  }
  const witness=dfs(initial,0,[]);
  return witness?{status:"LINEARIZABLE",witness,explored}:{status:exhausted?"INCONCLUSIVE":"NONLINEARIZABLE",explored};
}
function java_tests(){
  const p=(id,start,end,value,seq,count=2)=>({id,start,end,kind:"publish",arg:{value},result:{receipt:seq===null?null:{subscribers:count,accepted:count,dropped:0,coalesced:0,sequence:seq}}});
  const r=(id,start,end,subscriber,sequence=null,value="")=>({id,start,end,kind:"read",arg:{subscriber},result:{event:sequence===null?null:{sequence,value}}});
  const h=(...operations)=>({profile:"java-reliable-outstanding-v1",channel_capacity:1,subscribers:["a","b"],operations});
  const a=p("p",0,3,"x",2),b=p("q",1,2,"y",1);
  const cases=[
    ["two outstanding despite capacity one",h(a,b,r("r",4,5,"a",1,"y"),p("z",6,7,"z",null),r("s",8,9,"b",1,"y"),p("w",10,11,"w",3)),"LINEARIZABLE"],
    ["false rejection at channel capacity",h(p("p",0,1,"x",1),p("q",2,3,"y",null)),"NONLINEARIZABLE"],
    ["accept beyond backlog",h(p("p",0,1,"x",1),p("q",2,3,"y",2),p("z",4,5,"z",3)),"NONLINEARIZABLE"],
    ["out of order event",h(a,b,r("r",4,5,"a",2,"x")),"NONLINEARIZABLE"],
    ["wrong event sequence",h(p("p",0,1,"x",1),r("r",2,3,"a",2,"x")),"NONLINEARIZABLE"],
    ["partial fanout",h(a,b,r("r",4,5,"a",1,"y"),p("z",6,7,"z",null),r("s",8,9,"a",2,"x"),r("t",10,11,"a",3,"z")),"NONLINEARIZABLE"],
    ["empty accepted advances",{...h(p("p",0,1,"x",1,0),p("q",2,3,"y",2,0)),subscribers:[]},"LINEARIZABLE"],
    ["reject then no sequence leak",h(a,b,p("z",4,5,"z",null),r("r",6,7,"a",1,"y"),r("s",8,9,"b",1,"y"),p("w",10,11,"w",4)),"NONLINEARIZABLE"],
    ["wrong subscriber count",h(p("p",0,1,"x",1,1)),"NONLINEARIZABLE"],
    ["invented rejected receipt",h({...p("p",0,1,"x",null),result:{receipt:null,sequence:0}}),"INVALID"],
    ["invented read metadata",h({...r("r",0,1,"a"),result:{event:null,value:""}}),"INVALID"],
    ["real time",h(p("p",0,1,"x",2),p("q",2,3,"y",1)),"NONLINEARIZABLE"]
  ];
  for(const [name,trace,status] of cases){const result=check_java_history(trace);if(result.status!==status)throw Error(name+" "+JSON.stringify(result));}
  if(check_java_history(cases[0][1],1).status!=="INCONCLUSIVE")throw Error("budget promoted");
  let combinations=0;
  for(let n=2;n<=4;n++)for(let mask=0;mask<(1<<n);mask++){
    let seq=0;const ops=Array.from({length:n},(_,i)=>p("p"+i,i,n+i,"v"+i,(mask&(1<<i))?++seq:null));
    const status=seq===2?"LINEARIZABLE":"NONLINEARIZABLE";
    if(check_java_history(h(...ops)).status!==status)throw Error("overlap combination mismatch");combinations++;
  }
  return {named:cases.length+1,combinations,total:cases.length+1+combinations,evidence:"SYNTHETIC_JAVA_HOST_PROFILE_ONLY"};
}
export {check_java_history,java_tests};
