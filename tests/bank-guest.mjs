// Test-only subprocess adapter for the JS TCP bank harness. No Native Image claim.
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {join,delimiter,resolve} from 'node:path';

const here = fileURLToPath(new URL('.',import.meta.url));
const run = (file,args)=>execFileSync(file,args,{encoding:'utf8',timeout:10000});
export function build(dir) {
  const classes = resolve(process.env.ATTO_JAVA_CLASSES || join(here,'../target/classes'));
  run('javac',['-cp',classes,'-d',dir,join(here,'BankCompile.java')]);
  run('java',['-cp',dir+delimiter+classes,'BankCompile',dir]);
  for (const field of ['count','balance']) {
    const path = join(dir,field);
    run('javac',['-d',path,join(path,'AttoDurableCounterV1.java'),join(here,'BankTransition.java')]);
  }
}

export function load(dir,field) {
  return (...words)=>{
    if (words.length!==3 || words.some(x=>typeof x!=='bigint'||BigInt.asIntN(64,x)!==x))
      throw new TypeError('expected three signed i64 BigInts');
    const output = run('java',['-cp',join(dir,field),'BankTransition',...words.map(String)]).trim();
    if (!/^-?[0-9]+$/.test(output)) throw Error('invalid transition response');
    return BigInt(output);
  };
}
