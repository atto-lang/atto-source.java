// Independent finite sequential replay-read reference. Scaled bounds and binary data; not compiler, transport or production runtime refinement.
// Compare independent retained-array slice oracle with indexed circular storage; all invalid inputs and terminal empty reads are distinct.
function run(){
  const eq=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  const MAX=4, LIMIT=8;
  const mutants={sizeBeforeGeneration:0,offsetBeforeSize:0,expiredAsEmpty:0,futureAsEmpty:0,relativeRingIndex:0,ignoreReadMaximum:0,emptyTailAsError:0};
  let states=0, checks=0, accepted=0, rejected=0;
  for(let capacity=1;capacity<=4;capacity++)for(let produced=0;produced<=LIMIT;produced++){
    const floor=Math.max(0,produced-capacity), retained=produced-floor;
    for(let mask=0;mask<(1<<retained);mask++){
      const bytes=Array.from({length:retained},(_,i)=>(mask>>i)&1);
      const ring=Array(capacity).fill(null);
      for(let i=0;i<retained;i++)ring[(floor+i)%capacity]=bytes[i];
      const oracle=(generation,offset,maximum)=>{
        if(generation!==1)return "StaleGeneration";
        if(maximum<1||maximum>MAX)return "InvalidReadSize";
        if(offset<floor)return "ReplayWindowExpired";
        if(offset>produced)return "OffsetNotProduced";
        return bytes.slice(offset-floor,offset-floor+maximum);
      };
      const machine=(generation,offset,maximum,mutant="")=>{
        const invalid=maximum<1||maximum>MAX;
        if(mutant==="sizeBeforeGeneration"&&invalid)return "InvalidReadSize";
        if(generation!==1)return "StaleGeneration";
        if(mutant==="offsetBeforeSize"&&offset<floor)return "ReplayWindowExpired";
        if(invalid)return "InvalidReadSize";
        if(offset<floor)return mutant==="expiredAsEmpty"?[]:"ReplayWindowExpired";
        if(offset>produced)return mutant==="futureAsEmpty"?[]:"OffsetNotProduced";
        const available=produced-offset;
        if(mutant==="emptyTailAsError"&&available===0)return "OffsetNotProduced";
        const count=mutant==="ignoreReadMaximum"?available:Math.min(maximum,available);
        return Array.from({length:count},(_,i)=>ring[((mutant==="relativeRingIndex"?offset-floor:offset)+i)%capacity]);
      };
      states++;
      for(const generation of [0,1,2])for(let offset=-1;offset<=LIMIT+1;offset++)for(let maximum=-1;maximum<=MAX+1;maximum++){
        const before=JSON.stringify({bytes,ring});
        const want=oracle(generation,offset,maximum), got=machine(generation,offset,maximum);
        checks++;
        if(!eq(want,got))throw Error("read refinement mismatch");
        if(Array.isArray(got)){
          accepted++;
          if(got.length>maximum||got.length>produced-offset||got.some(x=>x!==0&&x!==1))throw Error("read range invariant");
        }else rejected++;
        if(before!==JSON.stringify({bytes,ring}))throw Error("read mutated retained bytes");
        for(const mutant of Object.keys(mutants))if(!eq(want,machine(generation,offset,maximum,mutant)))mutants[mutant]++;
      }
    }
  }
  if(!accepted||!rejected||Object.values(mutants).some(x=>!x))throw Error("vacuous model or mutant");
  return {states,checks,accepted,rejected,mutants};
}
console.log(JSON.stringify(run()));
