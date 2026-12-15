import {mkdirSync,readFileSync,writeFileSync} from 'node:fs';
import {join,resolve} from 'node:path';
import {boundaryGuests} from './boundary-guests.mjs';
function validateCorpus(c) {
  if(JSON.stringify([c.baselineCases,c.baselineGuests,c.admitted,c.controls,c.guests.length])!=="[140,20,51,4,24]")throw Error("unexpected corpus census");
  const names=new Set();let digest=0xcbf29ce484222325n,baseline=0,controls=0;
  for(const g of c.guests){
    if(!/^(clock_ok|claim_allowed|complete_allowed|renew_allowed)-[0-6](?:-wrong-oracle)?$/.test(g.name)||names.has(g.name)||g.cases!==7)throw Error("unexpected guest identity");
    names.add(g.name);
    const control=g.name.endsWith("-wrong-oracle");
    if(g.expected!==(control?1n:42n))throw Error("unexpected result");
    if(control)controls++;else baseline++;
    for(const ch of g.name+"\0"+g.expected+"\0"+g.source+"\0"){
      if(ch.charCodeAt(0)>127)throw Error("non-ASCII guest");
      digest=BigInt.asUintN(64,(digest^BigInt(ch.charCodeAt(0)))*0x100000001b3n);
    }
  }
  if(baseline!==20||controls!==4||digest.toString(16)!=="1f8cea124e320fac")throw Error("corpus identity mismatch");
  return c.guests.map(g=>g.name+".atto\t"+g.expected+"\n").join("");
}
const [out]=process.argv.slice(2);
if(!out||process.argv.length!==3)throw Error('usage: node materialize-boundaries.mjs new-output-directory');
const directory=resolve(out);
const corpus=boundaryGuests(readFileSync(new URL('./lease-guards.atto',import.meta.url),'utf8'));
const manifest=validateCorpus(corpus);
mkdirSync(directory);
for(const g of corpus.guests)writeFileSync(join(directory,g.name+'.atto'),g.source,{encoding:'ascii',flag:'wx'});
writeFileSync(join(directory,'expected.tsv'),manifest,{encoding:'ascii',flag:'wx'});
console.log('QUEUE_LEASE_CORPUS_MATERIALIZED cases=140 admitted=51 guests=20 controls=4 digest=1f8cea124e320fac');
