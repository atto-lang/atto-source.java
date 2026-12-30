// Portable bounded reference, not a proof of IncrementalCompiler implementation.
// ABI 0/1, expected 2 means a generic consumer that admits either ABI; source-body bits abstract distinct fingerprints.
// Assumes a complete resolved two-unit graph, exact fingerprints and serial atomic publication.
function verifyImportTransaction() {
  const requests=[];
  for(const abi of [0,1])for(const impl of [0,1])for(const expected of [0,1,2])
    for(const mainBody of [0,1])for(const resolved of [false,true])for(const lexical of [false,true])
      requests.push([abi,impl,expected,mainBody,resolved,lexical]);
  const admissible=r=>r[4]&&r[5]&&(r[2]===2||r[0]===r[2]);
  const states=[null,...requests.filter(admissible).map(r=>r.slice(0,4))];
  const equal=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
  // Independent spec: rejection is identity; successful reuse iff cache keys match.
  function oracle(old,r){
    if(!admissible(r))return {state:old,rebuilt:[],accepted:false};
    const next=r.slice(0,4);
    const key=(s,unit)=>s===null?null:unit===0?JSON.stringify(s.slice(0,2)):JSON.stringify([s[2],s[3],s[0]]);
    return {state:next,rebuilt:[0,1].filter(u=>key(old,u)!==key(next,u)),accepted:true};
  }
  // Reference incremental transition using explicit change classification.
  function incremental(old,r,fault='none'){
    const [abi,impl,expected,body,resolved,lexical]=r;
    const valid=(resolved||fault==='ignoreResolution')&&(lexical||fault==='ignoreLexical')&&(expected===2||expected===abi||fault==='ignoreContract');
    if(!valid)return {state:fault==='partialPublish'?r.slice(0,4):old,rebuilt:[],accepted:false};
    const helper=old===null||old[0]!==abi||(fault!=='ignoreHelperBody'&&old[1]!==impl);
    const importer=old===null||old[2]!==expected||old[3]!==body||(fault!=='ignoreDependencyABI'&&old[0]!==abi);
    return {state:r.slice(0,4),rebuilt:[...(helper?[0]:[]),...(importer?[1]:[])],accepted:true};
  }
  const faults=['ignoreResolution','ignoreLexical','ignoreContract','partialPublish','ignoreHelperBody','ignoreDependencyABI'];
  const counts={states:states.length,requests:requests.length,transitions:0,rejected:0,exactReuse:0,helperOnly:0,twoStepHistories:0,mutants:Object.fromEntries(faults.map(x=>[x,0]))};
  for(const state of states)for(const request of requests){
    const expected=oracle(state,request),actual=incremental(state,request);
    if(!equal(expected,actual))throw Error('one-step refinement mismatch');
    counts.transitions++;
    if(!actual.accepted){counts.rejected++;if(!equal(actual.state,state))throw Error('rollback mismatch');}
    if(actual.accepted&&actual.rebuilt.length===0)counts.exactReuse++;
    if(actual.accepted&&equal(actual.rebuilt,[0]))counts.helperOnly++;
    for(const fault of faults)if(!equal(incremental(state,request,fault),expected))counts.mutants[fault]++;
    for(const next of requests){
      if(!equal(incremental(actual.state,next),oracle(expected.state,next)))throw Error('two-step refinement mismatch');
      counts.twoStepHistories++;
    }
  }
  if(Object.values(counts.mutants).some(n=>n===0))throw Error('mutation control survived');
  return counts;
}
console.log('STRICT_IMPORT_TRANSACTION_REFERENCE_PASS '+JSON.stringify(verifyImportTransaction()));
