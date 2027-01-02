import {compileBody} from './emit.mjs';
import {readFileSync, writeFileSync, mkdtempSync, rmSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
import assert from 'node:assert/strict';

const [js, root, mode] = process.argv.slice(2);
assert.ok(!mode || ['--main','--edits'].includes(mode), 'expected --main, --edits or no mode');
const suites = mode === '--main' ? [['typed-v1',22,13]] :
  [['rendezvous-v1',24,0],['typed-v1',27,16]];
if (mode === '--edits') suites.push(['edits-v1',10,0]);
const hosted = {layer:'std', hostedJvm:true};
const baseline = readFileSync(join(root,'typed-v1','mixed-all.atto'),'utf8');
for (const target of [undefined, {layer:'core',hostedJvm:true}, {layer:'alloc',hostedJvm:true},
                      {layer:'std'}, {layer:'std',hostedJvm:false}]) {
  await assert.rejects(compileBody(js,baseline,target), /E_JVM_SELECT_TARGET/);
}
const methods = [], calls = [], expected = [];
for (const [suite,count,negative] of suites) {
  const dir = join(root, suite);
  const rows = JSON.parse(readFileSync(join(dir,'cases.json')));
  assert.equal(rows.length,count);
  assert.equal(new Set(rows.map(r => r.name)).size,count);
  assert.equal(rows.filter(r => r.reject).length,negative);
  for (const r of rows) {
    assert.match(r.name,/^[a-z0-9-]+$/);
    const source = readFileSync(join(dir,r.name+'.atto'),'utf8');
    if (r.reject) {
      await assert.rejects(compileBody(js,source,hosted), e =>
        e.message.includes('E_LIVE_SELECT_PROFILE') && e.message.includes(r.reject));
      continue;
    }
    const name = 'guest' + methods.length;
    const body = await compileBody(js,source,hosted);
    methods.push('long '+name+'() {\n'+body+'\n}');
    calls.push('try { System.out.println(new Suite().'+name+'()); } ' +
      'catch (GuestError e) { System.out.println(e.getMessage()); }');
    expected.push(String(r.error ?? r.value));
  }
}
// Source-level edit and receipt regression. The first batch is ineffective,
// the second reverses a change and must nevertheless publish one generation.
const regression = `pub susp fnc main(): int {
  val Channel<int> a = Channel.new<int>(1);
  val Channel<int> b = Channel.new<int>(1);
  val SelectPlan<int> p = SelectPlan.new<int>();
  p.clear();
  p.put(8,a);
  p.put(7,b);
  p.edit { p.enable(7); p.remove(99); };
  p.edit { p.disable(8); p.enable(8); };
  p.put(7,b);
  writech b,37;
  const Selection<int> r = await select from p;
  p.clear();
  return r.value + r.index + r.version;
}`;
methods.push('long receipt() {\n' + await compileBody(js,regression,hosted) + '\n}');
calls.push('System.out.println(new Suite().receipt());');
expected.push('42');

methods.push(`void projectionCheck() {
    Channel a = new Channel(1);
    Plan plan = new Plan();
    int[] runs = {0};
    plan.add(read(4, 1, h -> { runs[0]++; return h.member(0); }, a));
    Ticket t = start(plan, true);
    write(a, 23);
    plan.reset();
    if (runs[0] != 1 || t.join().value() != 23 || t.join().value() != 23 || runs[0] != 1)
        throw new AssertionError("projection replay");
    plan.add(read(5, 1, h -> h.boolMember(0), a));
    Ticket bad = start(plan, true);
    write(a, 2);
    try { bad.join(); throw new AssertionError("accepted bad bool"); }
    catch (GuestError e) { if (!"E_SELECT_BOOL_ENCODING".equals(e.getMessage())) throw e; }
    if (!a.queue.isEmpty()) throw new AssertionError("replayed committed input");
}`);
calls.push('new Suite().projectionCheck();');
const lane = readFileSync(new URL('Lane.java',import.meta.url),'utf8');
const suite = `class Suite extends Lane {
  public static void main(String[] args) {
    ${calls.join('\n    ')}
  }
  ${methods.join('\n')}
}`;
const tmp = mkdtempSync(join(tmpdir(),'atto-jvm-'));
try {
  const file = join(tmp,'Suite.java');
  writeFileSync(file,lane.replace('// ENTRY_POINT',()=>suite));
  const r = spawnSync('java',['-XX:ActiveProcessorCount=1','-XX:TieredStopAtLevel=1',file],
    {encoding:'utf8',timeout:240000});
  if (r.error) throw r.error;
  assert.equal(r.status,0,r.stderr);
  assert.equal(r.stderr,'');
  assert.deepEqual(r.stdout,expected.join('\n')+'\n');
  console.log('PASS', expected.length - 1, 'JVM guest outcomes and',
    suites.reduce((n,s) => n+s[2],0), 'frontend rejections plus edit, projection and layer regressions');
} finally { rmSync(tmp,{recursive:true,force:true}); }
