import assert from 'node:assert/strict';
import {readFileSync,writeFileSync,existsSync} from 'node:fs';
import {spawnSync} from 'node:child_process';

const lines=file=>readFileSync(file,'utf8').trim().split('\n');
const results=lines('calls');
assert.equal(results.length,80);
assert.equal(results.filter(v=>v==='7').length,7,'all deliberate training mutations must be detected');
assert.deepEqual(lines('rejected').sort(),['E_BORROW','E_BORROW','E_BORROW','E_MOVED']);
const checks=[];
function check(index,limit,status,value){
  checks.push(`
    result[0]=-777;
    storage[0]=100;
    storage[${limit}+1]=101;
    code=Guest${index}.run(frame,${limit}L,result);
    if (code!=${status} || result[0]!=${value}L || storage[0]!=100 || storage[${limit}+1]!=101)
      throw new AssertionError("guest ${index} limit ${limit} got " + code + " " + result[0]);`);
}
results.forEach((v,i)=>{
  assert.ok(existsSync('Guest'+i+'.java'));
  assert.match(v,/^(42|7)$/);
  check(i,1048576,0,v);
});
let id=results.length;
function emit(text,error){
  const source='case.atto',file='Guest'+id+'.java';
  writeFileSync(source,text);
  const p=spawnSync(process.env.DENSE_JAVA_EMITTER,[source,'-o',file],{encoding:'utf8',timeout:15000});
  assert.ifError(p.error);
  assert.equal(p.status,error?1:0,p.stderr);
  if(error){
    assert.ok(p.stderr.includes(error),p.stderr);
    assert.ok(!existsSync(file));
  }else return id++;
}
const sample=emit('pub fnc main(): int { val a = [1.5]; if a[0] eq 1.5 do return 42; fi return 1; }');
check(sample,32,0,42);
for(const n of [0,31,1048577])check(sample,n,3,-777);
for(const i of ['-1','1','4294967296','9223372036854775807']){
  const j=emit('fnc read_at(Array<float> a, int i): int { if a[i] eq 1.5 do return 42; fi return 1; } pub fnc main(): int { val a = [1.5]; return read_at(a,'+i+'); }');
  check(j,32,10,-777);
}
check(emit('pub fnc main(): int { val a = [1.0]; let int i = 9223372036854775807; return i + a.size; }'),32,1,-777);
check(emit('pub fnc main(): int { val a = [1.0]; val b = [2.0]; a.add(3.0); if a[1] neq 3.0 || b[0] neq 2.0 do return 1; fi return 42; }'),128,0,42);
check(emit('pub fnc main(): int { val a = [1.0]; let int i = 4294967296; a[i] = 0.0; return 0; }'),32,10,-777);
check(emit('pub fnc main(): int { val a = [1.0]; val b = [2.0]; a.add(3.0); return a.size; }'),79,3,-777);
emit('fnc recurse(int x): int { return recurse(x); } pub fnc main(): int { val a = [1.0]; return recurse(a.size); }','E_ARRAY_IR');
emit('pub fnc main(): int { val a = [1.0]; stdio.println(a.size); return 0; }','E_CHECKED_IR_PROFILE');
// Recompilation must never replace a previous successful unit.
const before=readFileSync('Guest0.java');
writeFileSync('case.atto','pub fnc main(): int { val a = [0.5]; return a.size; }');
const duplicate=spawnSync(process.env.DENSE_JAVA_EMITTER,['case.atto','-o','Guest0.java'],
                          {encoding:'utf8',timeout:15000});
assert.ifError(duplicate.error);
assert.equal(duplicate.status,1,duplicate.stderr);
assert.deepEqual(readFileSync('Guest0.java'),before);
writeFileSync('Batch.java',`
package dev.oreslang.fp64.dense;

public final class Batch {
  public static void main(String[] args) {
    byte[] storage = new byte[1048579];
    Frame frame = new Frame(storage, 1, storage.length-2);
    long[] result = {-777};
    int code;
    for (int repeat=0; repeat<2; repeat++) {
${checks.join('\n')}
    }
    result[0]=-777;
    if (Guest${sample}.run(frame,-1L,result)!=3 || Guest${sample}.run(frame,32L,null)!=3 ||
        Guest${sample}.run(frame,32L,new long[0])!=3 || Guest${sample}.run(null,32L,result)!=3 ||
        Guest${sample}.run(new Frame(storage,3,31),32L,result)!=3 || result[0]!=-777)
        throw new AssertionError("bad host span or output accepted");
    // Starting a new invocation clears exactly the lent prefix.
    java.util.Arrays.fill(storage,(byte) 91);
    frame.begin(32);
    for (int i=0;i<storage.length;i++) {
      if (storage[i] != (i>=1 && i<=32 ? 0 : 91)) throw new AssertionError("bad reset at "+i);
    }
    if (frame.reserve(32)!=0L) throw new AssertionError("stale cursor");
    System.out.println("FP64_JAVA_DENSE_PASS dense=74 tape=6 controls=12 denials=6 calls=${2*checks.length} invalid_host_calls=5 duplicate_output=1 reset=1");
  }
}
`);
