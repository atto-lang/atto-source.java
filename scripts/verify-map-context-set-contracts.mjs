// Bounded executable contract models. These are not proofs of the production Java implementation.
// Timer generation is deliberately reduced to 3; the source runtime uses uint32 generations.
// Domain sizes 1..5; map has one required and one optional key. No GC/AOT claim.
function verify(){
  const assert=(b,m)=>{if(!b)throw Error(m)};
  let setCases=0;
  const members=(d,m)=>Array.from({length:d},(_,i)=>i).filter(i=>m&(1<<i));
  for(let da=1;da<=5;da++)for(let db=1;db<=5;db++)for(let a=0;a<(1<<da);a++)for(let b=0;b<(1<<db);b++){
    const A=members(da,a),B=members(db,b),d=Math.max(da,db);
    for(let op=0;op<4;op++){
      const got=Array.from({length:d},(_,i)=>i).filter(i=>{const x=i<da&&!!(a&(1<<i)),y=i<db&&!!(b&(1<<i));return op===0?x||y:op===1?x&&y:op===2?x&&!y:x!==y});
      const want=op===0?[...new Set([...A,...B])]:op===1?A.filter(i=>B.includes(i)):op===2?A.filter(i=>!B.includes(i)):[...A.filter(i=>!B.includes(i)),...B.filter(i=>!A.includes(i))];
      assert(got.join(",")===want.sort((x,y)=>x-y).join(","),"set algebra mismatch");setCases++;
    }
  }
  // Required foo, optional bar; values 1 and 2 valid, 3 invalid.
  const actions=[["clear"],["del",0],["del",1]];
  for(let k=0;k<2;k++)for(let v=1;v<=3;v++)actions.push(["put",k,v]);
  for(let x=1;x<=3;x++)for(let y=1;y<=3;y++)actions.push(["batch",x,y]);
  let mapCases=0;
  function mapStep(s,a,mutant=false){
    const out=[...s];let ok=true;
    if(a[0]==="clear"){ok=false;}
    else if(a[0]==="del"){ok=a[1]!==0||mutant;if(ok)out[a[1]]=0;}
    else if(a[0]==="put"){ok=a[2]!==3;if(ok)out[a[1]]=a[2];}
    else{ok=a[1]!==3&&a[2]!==3;if(ok){out[0]=a[1];out[1]=a[2];}}
    return {ok,out:ok?out:[...s]};
  }
  function mapInvariant(mutant){
    for(let x=1;x<=2;x++)for(let y=0;y<=2;y++)for(const a of actions){
      const s=[x,y],r=mapStep(s,a,mutant);
      assert(r.out[0]!==0&&r.out.every(v=>v>=0&&v<3),"required presence or value domain violated");
      assert(r.ok||r.out.join()===s.join(),"failed operation mutated map");
      if(!mutant)mapCases++;
    }
  }
  mapInvariant(false);
  let timerStates=0,timerEdges=0;
  function timerInvariant(wrap){
    const start={g:[1,1],live:[false,false],used:0},q=[start],seen=new Set([JSON.stringify(start)]);
    for(let k=0;k<q.length;k++){
      const s=q[k], acts=[["arm"],["sentinel"]];
      for(let i=0;i<2;i++)for(let g=1;g<=3;g++)acts.push(["cancel",i,g],["fire",i,g]);
      for(const a of acts){
        const t={g:[...s.g],live:[...s.live],used:s.used};
        if(a[0]==="arm"){
          const i=t.g.findIndex((g,i)=>g!==0&&!t.live[i]);
          if(i>=0){const h=1<<(i*3+t.g[i]-1);assert(!(t.used&h),"timer handle reused");t.used|=h;t.live[i]=true;}
        }else if(a[0]!=="sentinel"){
          const i=a[1],g=a[2];
          if(t.live[i]&&t.g[i]===g){t.live[i]=false;t.g[i]=g===3?(wrap?1:0):g+1;}
          else assert(JSON.stringify(t)===JSON.stringify(s),"stale timer modified state");
        }else assert(JSON.stringify(t)===JSON.stringify(s),"sentinel consumed capacity");
        assert(t.g.every((g,i)=>g!==0||!t.live[i]),"retired slot live");
        const key=JSON.stringify(t);if(!seen.has(key)){seen.add(key);q.push(t);}
        if(!wrap)timerEdges++;
      }
    }
    if(!wrap)timerStates=seen.size;
  }
  timerInvariant(false);
  let slotsCases=0;
  for(let used=0;used<=64;used++)for(let requested=0;requested<=8;requested++){
    const ok=requested<=64-used, next=ok?used+requested:used;
    assert(next<=64&&(ok||next===used),"slot admission not atomic");
    if(requested===0)assert(next===used,"alias consumes capture slot");
    slotsCases++;
  }
  let mutants=0;
  for(const f of [()=>mapInvariant(true),()=>timerInvariant(true)]){try{f()}catch(e){mutants++;}}
  assert(mutants===2,"mutant escaped");
  return {setCases,mapCases,timerStates,timerEdges,slotsCases,mutants};
}
console.log(JSON.stringify(verify()));
