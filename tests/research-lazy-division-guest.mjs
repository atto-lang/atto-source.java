import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtempSync,readFileSync,writeFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';
const root=fileURLToPath(new URL('../',import.meta.url));
const bytes=readFileSync(new URL('./fixtures/research-lazy-division-corpus-v1.json',import.meta.url));
assert.equal(createHash('sha1').update('blob '+bytes.length+'\0').update(bytes).digest('hex'),'327ce5e87e0dfee41702c7595cf422ecccd1ba40');
const corpus=JSON.parse(bytes);
const literal=n=>n==='-9223372036854775808'?'(-9223372036854775807 - 1)': '('+n+')';
const wrapper='pub fnc main(): int { return 0; }';
assert.equal(corpus.source.split(wrapper).length,2);
const dir=mkdtempSync(join(tmpdir(),'atto-lazy-division-'));
const good=corpus.cases.filter(c=>c.fault===null);
assert.equal(good.length,65);
// Retain choose() exactly. A wrapper checks full-width values inside the guest;
// OS exit codes are only a success/failure sentinel, not the arithmetic result.
const source=corpus.source.replace(wrapper,'pub fnc main(): int {\n'+good.map((c,i)=>'if choose('+[c.flag,c.a,c.b].map(literal).join(',')+') neq '+literal(c.expected)+' then return '+(i+1)+'; fi').join('\n')+'\nreturn 99;\n}\n');
const invoke=(cmd,args,timeout=120000)=>{const r=spawnSync(cmd,args,{cwd:root,encoding:'utf8',timeout,maxBuffer:8*1024*1024});assert.ifError(r.error);assert.equal(r.signal,null);return r;};
// Candidate JVM-only positive lane. No Native Image or typed fault claim.
try{
 const src=join(dir,'guest.ores');writeFileSync(src,source);
 const probe=join(root,'contracts/v1/java_probe.py');
 const checked=invoke('python3',[probe,src]);assert.equal(checked.status,0,checked.stderr);
 const guest=invoke('python3',[probe,src,'--execute']);assert.equal(guest.status,99,guest.stderr);assert.equal(guest.stdout,'');assert.equal(guest.stderr,'');
 // Wrong expectation must produce a different exit via the same compiler path.
 const wrong=source.replace(' neq '+literal(good[0].expected),' neq (43)');
 assert.notEqual(wrong,source);writeFileSync(src,wrong);
 const control=invoke('python3',[probe,src,'--execute']);assert.equal(control.status,1,control.stderr);
 console.log('JVM_ADAPTED_GUEST positive=65 wrong-oracle-control=1; seven selected faults NOT_EXECUTED; native AOT NOT_EXECUTED');
}finally{rmSync(dir,{recursive:true,force:true});}
