// Actual source emission and managed/native compilation; independent vector oracle.
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdirSync,writeFileSync,readFileSync,existsSync} from 'node:fs';
import {join,resolve} from 'node:path';
const [backend,root,...compiler]=process.argv.slice(2);
assert(['java','net'].includes(backend)&&root&&compiler.length);
const dir=resolve(root);
mkdirSync(dir,{recursive:true});
let rng=0x5eedn;
function value(){rng=BigInt.asUintN(64,rng*6364136223846793005n+1n);return BigInt.asIntN(64,rng);}
function make(h){
 if(h===32)return Array.from({length:32},()=>['size']);
 if(h===33)return Array.from({length:17},(_,i)=>['add',BigInt(i)]);
 if(h===34)return [['size'],['get',null],['size']];
 if(h===35)return [...Array.from({length:16},(_,i)=>['add',i%2===0?-9223372036854775808n:9223372036854775807n]),...Array.from({length:16},(_,i)=>['get',i])];
 let ops=[],n=1+h%16;
 for(let i=0;i<n;i++){
  ops.push(['add',value()]);
  if(i===0||i===3||i===7||i===15)ops.push(['size']);
  if(i===2||i===5){let k=(h+i)%(i+1);ops.push(['set',k,-9223372036854775808n],['get',k]);}
 }
 ops.push(['set',null,42n],['get',null],['size']);return ops;
}
function source(ops,selected){
 const code=ops.map(([op,a,b])=>{
  if(op==='add')return 'v.add('+a+');';
  if(op==='size')return 'stdio.println(v.size);';
  const i=a===null?'chosen':String(a);
  return op==='set'?'v.set('+i+','+b+');':'stdio.println(v.get('+i+'));';
 }).join(' ');
 return 'fnc index():int{return '+selected+';} pub fnc main():void{let mut Array<int> v = new Array<int>(); val int chosen=index(); '+code+' return;}';
}
function oracle(ops,budget,index){
 if(budget<8||budget>248)return [12];
 const values=[],lines=[];let cap=1,used=8;
 for(const [op,a,b] of ops){
  if(op==='add'){
   if(values.length===cap){if(cap===16||used+16*cap>budget)return [12,...lines];used+=16*cap;cap*=2;}
   values.push(a);
  }else if(op==='size')lines.push(String(values.length));
  else{
   const k=a===null?index:BigInt(a);
   if(k<0n||k>=BigInt(values.length))return [10,...lines];
   if(op==='set')values[Number(k)]=b;else lines.push(values[Number(k)].toString());
  }
 }return [0,...lines];
}
function compile(text,id,ok){
 const input=join(dir,'case-'+id+'.atto'),out=join(dir,'Guest'+id+(backend==='java'?'.java':'.cs'));
 writeFileSync(input,text);
 const args=backend==='java'?[input,out]:['emit-growing-array-host-backed-v1',input,'--out',out];
 const r=spawnSync(compiler[0],[...compiler.slice(1),...args],{encoding:'utf8',timeout:30000});
 assert.ifError(r.error);assert.equal(r.signal,null);
 if(ok){assert.equal(r.status,0,r.stderr);assert(existsSync(out));}
 else{assert.notEqual(r.status,0,'accepted invalid source '+id);assert(!existsSync(out),'partial artifact');}
}
let rows=[],expected=[],success=0,indexErrors=0,budgetErrors=0,lines=0;
const indices=[-9223372036854775808n,-1n,0n,1n,15n,16n,4294967296n,9223372036854775807n],budgets=[-1,0,7,8,9,22,23,24,25,54,55,56,57,118,119,120,121,247,248,249];
function add(h,index,budget,closed,ops){
 const e=oracle(ops,budget,index);rows.push([h,index,budget,closed].join(' '));expected.push(e.join(' '));lines+=e.length-1;
 if(e[0]===0)success++;else if(e[0]===10)indexErrors++;else budgetErrors++;
}
for(let h=0;h<36;h++){
 const ops=make(h),selected=indices[h%indices.length];
 compile(source(ops,selected),h,true);
 for(const b of budgets)for(const i of indices)for(let repeat=0;repeat<2;repeat++)add(h,i,b,0,ops);
 add(h,selected,248,1,ops);
}
const good=source([['add',42n],['get',0]],0n);
const negatives=[
 good.replace('Array<int> v','Array<bool> v'),
 good.replace('v.add(42)','v.add(9223372036854775808)'),
 good.replace('v.add(42)','v.add(-9223372036854775809)'),
 good.replace('v.add(42)','v.add(true)'),
 good.replace('v.add(42);','let mut Array<int> alias=v;'),
 good+' trailing',
 good.replace('v.add(42);','v.add(0);'.repeat(33)),
 good.replace('stdio.println','stdio.\u202eprintln'),
 good.replace('chosen=index()','v=index()'),
 good.replace('v.get(0)','v.get(0)+1'),
 source([],0n),
 good.replace('val int chosen','val int index'),
 good.replace('v.get(0)','v.get(9223372036854775808)'),
 good.replace('v.get(0)','v.get(-9223372036854775809)')
];
for(let i=0;i<negatives.length;i++)compile(negatives[i],100+i,false);
assert.equal(rows.length,11556);
writeFileSync(join(dir,'requests.txt'),rows.join('\n')+'\n');
writeFileSync(join(dir,'expected.txt'),expected.join('\n')+'\n');
writeFileSync(join(dir,'counts.txt'),JSON.stringify({programs:36,runs:rows.length,success,indexErrors,budgetErrors,lines,rejected:negatives.length})+'\n');
if(backend==='java'){
 const cases=Array.from({length:36},(_,h)=>'case '+h+':{var r=closed==1?Guest'+h+'.run_closed(ledger,out):Guest'+h+'.run(ledger,index,budget,out);status=r.status();count=r.count();break;}').join('\n');
 writeFileSync(join(dir,'Driver.java'),'import dev.atto.runtime.memory.*;\nimport java.util.*;\npublic class Driver{public static void main(String[] args){var ledger=new MultiPoolReservationLedgerV1(new long[]{248,1},2);long peer=ledger.reserve(new boolean[]{false,true},new long[]{0,1});if(peer==0)throw new AssertionError();var scan=new Scanner(System.in);long[] out=new long[32],debt=new long[2];while(scan.hasNextInt()){int id=scan.nextInt();long index=scan.nextLong();int budget=scan.nextInt(),closed=scan.nextInt();Arrays.fill(out,-123L);int status,count;switch(id){'+cases+' default:throw new AssertionError();}if(!ledger.snapshot_into(debt)||debt[0]!=0||debt[1]!=1||count<0||count>32)throw new AssertionError();for(int j=count;j<32;j++)if(out[j]!=-123L)throw new AssertionError();System.out.print(status);for(int j=0;j<count;j++)System.out.print(" "+out[j]);System.out.println();}if(!ledger.acknowledge_reclaim(peer)||!ledger.snapshot_into(debt)||debt[0]!=0||debt[1]!=0)throw new AssertionError();}}\n');
}else{
 const cases=Array.from({length:36},(_,h)=>'case '+h+':{var r=closed==1?Guest'+h+'.RunClosed(ledger,output):Guest'+h+'.Run(ledger,index,budget,output);status=r.Status;count=r.Count;break;}').join('\n');
 writeFileSync(join(dir,'Driver.cs'),'using System;using Ores.Net.Runtime;using System.Globalization;\npublic static class Driver {public static void Main(){var ledger=new MultiPoolReservationLedgerV1(new ulong[]{248,1},2);if(!ledger.TryReserveValue(new ulong?[]{null,1},out var peer))throw new Exception();var output=new long[32];var debt=new ulong[2];string? line;while((line=Console.ReadLine())!=null){var f=line.Split(" ");int id=int.Parse(f[0],CultureInfo.InvariantCulture);long index=long.Parse(f[1],CultureInfo.InvariantCulture);int budget=int.Parse(f[2]),closed=int.Parse(f[3]);Array.Fill(output,-123L);int status,count;switch(id){'+cases+' default:throw new Exception();}if(!ledger.SnapshotInto(debt)||debt[0]!=0||debt[1]!=1||count<0||count>32)throw new Exception();for(int j=count;j<32;j++)if(output[j]!=-123L)throw new Exception();Console.Write(status);for(int j=0;j<count;j++)Console.Write(" "+output[j]);Console.WriteLine();}if(!ledger.AcknowledgeReclaimValue(peer)||!ledger.SnapshotInto(debt)||debt[0]!=0||debt[1]!=0)throw new Exception();}}\n');
}
console.log('MANAGED_ARRAY_CORPUS_GENERATED programs=36 runs=11556 rejects=14');
