#!/usr/bin/env node
// The suites compile one guest at a time, including expected denials.
import assert from 'node:assert/strict';
import {existsSync,readFileSync,appendFileSync} from 'node:fs';
import {join} from 'node:path';
import {spawnSync} from 'node:child_process';

const {DENSE_JAVA_EMITTER,WASM_EMITTER,DENSE_JAVA_BATCH}=process.env;
const [input,flag,output]=process.argv.slice(2);
assert.equal(flag,'-o');
const lines=join(DENSE_JAVA_BATCH,'calls');
const id=existsSync(lines)?readFileSync(lines,'utf8').trim().split('\n').length:0;
const file=join(DENSE_JAVA_BATCH,'Guest'+id+'.java');
function invoke(command,out){
  const p=spawnSync(command,[input,flag,out],{encoding:'utf8',timeout:15000});
  assert.ifError(p.error);
  assert.equal(p.signal,null,p.stderr);
  return p;
}
const wasm=invoke(WASM_EMITTER,output);
const java=invoke(DENSE_JAVA_EMITTER,file);
if(wasm.status!==0){
  const error=wasm.stderr.match(/\bE_(?:MOVED|BORROW)\b/)?.[0];
  assert.ok(error,wasm.stderr);
  assert.equal(java.status,1,java.stderr);
  assert.ok(java.stderr.includes(error),java.stderr);
  assert.ok(!existsSync(file));
  appendFileSync(join(DENSE_JAVA_BATCH,'rejected'),error+'\n');
  process.stderr.write(wasm.stderr);
  process.exitCode=wasm.status;
}else{
  assert.equal(java.status,0,java.stderr);
  const mod=new WebAssembly.Module(readFileSync(output));
  const guest=new WebAssembly.Instance(mod,{}).exports;
  const value=guest.main();
  assert.equal(guest.panic_code.value,0);
  appendFileSync(lines,String(value)+'\n');
}
