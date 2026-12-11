// Independent finite-state reference for #1321/#1322, not implementation refinement.
// Pre-issued tickets, one distinct payload per ticket; atomic transitions only.
// No async readers, publication lag, wrong-queue calls, reused tickets or counter overflow.
function verifyBoundedQueue(N,capacity,budget,mutation="none") {
  const initial={closed:false,loc:Array(N).fill("fresh"),ticket:Array(N).fill("issued"),buffer:[],pending:[],admitted:[],delivered:[],rejected:[]};
  const key=s=>JSON.stringify(s), clone=s=>JSON.parse(key(s));
  const assert=(ok,msg)=>{if(!ok)throw Error(msg);};
  const eq=(a,b)=>key(a)===key(b);
  const check=s=>{
    assert(s.buffer.length<=capacity&&s.pending.length<=budget,"capacity");
    assert(!s.closed||!s.pending.length,"pending after close");
    for(let i=0;i<N;i++){
      const l=s.loc[i];
      for(const [name,list] of [["buffer",s.buffer],["pending",s.pending],["delivered",s.delivered],["rejected",s.rejected]])
        assert(list.filter(x=>x===i).length===Number(l===name),"payload conservation: "+name);
      assert(["fresh","pending","buffer","delivered","rejected"].includes(l),"payload location");
      assert(s.admitted.filter(x=>x===i).length===Number(l==="buffer"||l==="delivered"),"admission irrevocability");
      assert((l==="pending")===(s.ticket[i]==="claimed"),"ticket claim");
      if(l==="fresh")assert(["issued","pre_cancelled"].includes(s.ticket[i]),"fresh ticket");
      else if(l!=="pending")assert(["settled","cancelled"].includes(s.ticket[i]),"terminal ticket");
    }
    assert(eq(s.admitted,[...s.delivered,...s.buffer]),"FIFO delivery");
  };
  const reject=(s,i,cancel=false)=>{s.loc[i]="rejected";if(mutation!=="drop-rejection")s.rejected.push(i);s.ticket[i]=cancel?"cancelled":"settled";};
  const admit=(s,i)=>{s.loc[i]="buffer";s.ticket[i]="settled";s.buffer.push(i);s.admitted.push(i);};
  const next=s=>{
    const out=[];
    const add=(name,fn)=>{const t=clone(s);fn(t);out.push([name,t]);};
    for(let i=0;i<N;i++){
      if(s.loc[i]==="fresh"){
        if(s.ticket[i]==="issued")add("cancel-before "+i,t=>{t.ticket[i]="pre_cancelled";});
        for(const async of [false,true])add((async?"async ":"try ")+i,t=>{
          if(t.closed||t.ticket[i]==="pre_cancelled"){reject(t,i,t.ticket[i]==="pre_cancelled"&&!t.closed);return;}
          if(t.buffer.length<capacity&&!t.pending.length){admit(t,i);return;}
          if(async&&(t.pending.length<budget||mutation==="ignore-budget")){t.pending.push(i);t.loc[i]="pending";t.ticket[i]="claimed";return;}
          reject(t,i);
        });
      }
      if(s.loc[i]==="pending")add("cancel-pending "+i,t=>{t.pending=t.pending.filter(x=>x!==i);reject(t,i,true);});
      if(s.loc[i]==="buffer")add("late cancel "+i,t=>{if(mutation==="revoke-admitted"){t.buffer=t.buffer.filter(x=>x!==i);reject(t,i,true);}});
    }
    if(s.buffer.length)add("pop",t=>{
      const i=t.buffer.shift();t.loc[i]="delivered";t.delivered.push(i);
      if(!t.closed&&t.pending.length)admit(t,mutation==="lifo-pending"?t.pending.pop():t.pending.shift());
    });
    if(!s.closed)add("close",t=>{t.closed=true;for(const i of t.pending)reject(t,i);t.pending=[];});
    return out;
  };
  const seen=new Set([key(initial)]), work=[[initial,[]]];let edges=0;
  for(let p=0;p<work.length;p++){
    const [s,path]=work[p];
    check(s);
    for(const [label,t] of next(s)){
      edges++;
      try{
        check(t);
        if(label==="pop"&&!s.closed&&s.pending.length)assert(t.admitted.at(-1)===s.pending[0],"FIFO pending admission");
        if(label==="close")assert(eq(t.buffer,s.buffer),"drain committed values after close");
        if(s.closed)assert(eq(t.admitted,s.admitted),"no admission after close");
      }catch(e){return {counterexample:[...path,label],error:e.message};}
      const k=key(t);if(!seen.has(k)){seen.add(k);work.push([t,[...path,label]]);}
    }
  }
  return {states:seen.size,edges};
}
const expected = [[[3,1,1],{"states":520,"edges":1748}],[[3,1,2],{"states":526,"edges":1778}],[[4,1,2],{"states":4672,"edges":17960}],[[4,2,1],{"states":4024,"edges":16472}],[[4,2,2],{"states":4048,"edges":16616}]];
for (const [config, counts] of expected) {
  const actual = verifyBoundedQueue(...config);
  if (JSON.stringify(actual) !== JSON.stringify(counts)) throw Error(JSON.stringify({config,actual,counts}));
  console.log('baseline',JSON.stringify({config,...actual}));
}
const mutations = [["drop-rejection",{"counterexample":["cancel-before 0","try 0"],"error":"payload conservation: rejected"}],["revoke-admitted",{"counterexample":["try 0","late cancel 0"],"error":"admission irrevocability"}],["lifo-pending",{"counterexample":["try 0","async 1","async 2","pop"],"error":"FIFO pending admission"}],["ignore-budget",{"counterexample":["try 0","async 1","async 2","async 3"],"error":"capacity"}]];
for (const [mutation, expected] of mutations) {
  const actual = verifyBoundedQueue(4,1,2,mutation);
  if (JSON.stringify(actual) !== JSON.stringify(expected)) throw Error(JSON.stringify({mutation,actual,expected}));
  console.log(mutation,JSON.stringify(actual));
}
