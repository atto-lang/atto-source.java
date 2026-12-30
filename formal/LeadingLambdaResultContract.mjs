// Abstract result-clause contract; not a lexer, parser, type checker or implementation proof.
// Slots: leading angle, leading bullet, grouped head, body angle, postfix ascription.
// Type equality is nominal in this closed model; conversions and ownership are outside its domain.
function verify(){
 const options=[null,"int","bool","List<int>"];
 const vectors=[];
 for(const a of options)for(const b of options)for(const c of options)for(const d of options)for(const e of options)vectors.push([a,b,c,d,e]);
 function oracle(sites,body){const written=sites.filter(x=>x!==null);return written.length>1?"duplicate":written.length===1&&written[0]!==body?"mismatch":"ok";}
 function scan(sites,body,mutant="none"){let declared=null;for(let i=0;i<sites.length;i++){const t=sites[i];if(t===null||(mutant==="ignoreBullet"&&i===1))continue;if(declared!==null&&mutant!=="lastWins")return "duplicate";declared=t;}return declared!==null&&declared!==body&&mutant!=="ignoreType"?"mismatch":"ok";}
 let cases=0,accepted=0,rejected=0,nested=0;const mutants={lastWins:0,ignoreBullet:0,ignoreType:0,leakOuter:0};
 const valid=[];
 for(const s of vectors)for(const t of options.slice(1)){const e=oracle(s,t),a=scan(s,t);if(e!==a)throw Error("disagreement");cases++;if(e==="ok"){accepted++;valid.push([s,t]);}else rejected++;for(const m of ["lastWins","ignoreBullet","ignoreType"])if(scan(s,t,m)!==e)mutants[m]++;}
 for(const [outer,ot] of valid)for(const inner of vectors)for(const it of options.slice(1)){const expected=oracle(inner,it);if(scan(outer,ot)!=="ok"||scan(inner,it)!==expected)throw Error("scope disagreement");nested++;const inherited=outer.find(t=>t!==null);if(inherited&&scan([inherited,...inner],it)!==expected)mutants.leakOuter++;}
 if(Object.values(mutants).some(x=>x===0))throw Error("mutation survived");
 return {cases,accepted,rejected,nested,mutants};
}
console.log(JSON.stringify(verify()));
