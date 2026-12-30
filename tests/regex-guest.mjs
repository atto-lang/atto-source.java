import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {existsSync,mkdirSync,mkdtempSync,readFileSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
const fixture=readFileSync(new URL('../fixtures/regex/mixed-array.atto',import.meta.url),'utf8');
const tmp=mkdtempSync(join(tmpdir(),'java-regex-'));
let programs=0,comparisons=0,rejected=0;
import {fileURLToPath} from 'node:url';
const src=fileURLToPath(new URL('../src/main/java/',import.meta.url));
const checks=[];
const files=[],arms=[],inputs=[],answers=[];
function run(cmd,args,input='',failure=false){
  const r=spawnSync(cmd,args,{cwd:tmp,input,encoding:'utf8',maxBuffer:16<<20,timeout:cmd==='native-image'?900000:180000});
  if(r.error)throw r.error;
  assert.equal(r.signal,null);
  assert.equal(r.status===0,!failure,cmd+' '+r.stdout+r.stderr);
  return r;
}
function check(source,cases,diagnostics){
  const name='p'+checks.length;
  mkdirSync(join(tmp,name));
  writeFileSync(join(tmp,name,'guest.atto'),source);
  checks.push({name,cases,diagnostics});
}
function inspect({name,cases,diagnostics}){
  const path=name+'/AttoRegexGuest.java';
  if(diagnostics){
    assert.match(readFileSync(join(tmp,name,'error'),'utf8'),diagnostics);
    assert.ok(!existsSync(join(tmp,path)));
    rejected++;
    return;
  }
  if(!existsSync(join(tmp,path)))throw Error(name+' '+readFileSync(join(tmp,name,'error'),'utf8'));
  const code=readFileSync(join(tmp,path),'utf8');
  assert.doesNotMatch(code,/java\.util\.regex|dev\.oreslang/);
  // Isolate same-named output classes in one build for both runtimes.
  writeFileSync(join(tmp,path),'package '+name+';\n'+code);
  files.push(path);
  arms.push('case '+programs+' -> '+name+'.AttoRegexGuest.run('+(cases[0][0].length?'n':'')+');');
  for(const [args,want] of cases){
    inputs.push(programs+' '+(args[0]??0n));
    answers.push(String(want));
    comparisons++;
  }
  programs++;
}
try{
  writeFileSync(join(tmp,'Run.java'),`class Run {
    public static void main(String[] args) throws Exception {
      if(args.length==4)System.exit(dev.oreslang.compiler.RegexGuestV1.command(args));
      for(String name:args){
        try{
          dev.oreslang.compiler.RegexGuestV1.command(new String[]{"--regex-guest-v1",name+"/guest.atto","-o",name+"/AttoRegexGuest.java"});
        }catch(IllegalArgumentException | java.io.IOException e){
          java.nio.file.Files.writeString(java.nio.file.Path.of(name,"error"),e.toString());
        }
      }
    }
  }`);
  run('javac',['-encoding','UTF-8','-Xlint:all','-Werror','-sourcepath',src,'-d','compiler','Run.java']);
  // atto-platform-conformance #2482, regex-bang-full
  const examples=[
  {
    "source": "a|ab",
    "input": "ab",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "ab|a",
    "input": "ab",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a+?",
    "input": "aaa",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "(?:|a)",
    "input": "a",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a*?",
    "input": "",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a*?",
    "input": "aaa",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a|ab",
    "input": "abc",
    "expected": false,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a+?",
    "input": "ba",
    "expected": false,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "a+",
    "input": "",
    "expected": false,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "😀|😀a",
    "input": "😀a",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "😀|😀a",
    "input": "😀b",
    "expected": false,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "é",
    "input": "é",
    "expected": false,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "[a-z]+",
    "input": "abc",
    "expected": true,
    "status": "NOT_EXECUTED"
  },
  {
    "source": "[a-z]+",
    "input": "1abc",
    "expected": false,
    "status": "NOT_EXECUTED"
  }
];
  for(const {source,input,expected} of examples){
    assert.equal(typeof expected,'boolean');
    const guest='const Regex rx = Regex('+JSON.stringify(source)+'); define pub fnc classify(): int { return match<int> '+
      JSON.stringify(input)+' over regex! rx -> 1, _ -> 0 end; }';
    check(guest,[[[],expected?1n:0n]]);
  }
  // Exercise two layers of escaping, scalar boundaries, and dot newlines.
  for(const [pattern,input,want] of [
    ['\\d+','123',1n],['\\d+','１２３',0n],['\\.','.',1n],['\\.','x',0n],
    ['.','\r',0n],['.','\n',0n],['.','😀',1n],['.','\u{10ffff}',1n],
    ['[\ud7ff-\ue000]','\ud7ff',1n],['[\ud7ff-\ue000]','\ue000',1n],
    ['(a*)+','aaa',1n],['é','e\u0301',0n]
  ]){
    const source='const Regex rx = Regex('+JSON.stringify(pattern)+'); define pub fnc classify(): int { return match<int> '+
      JSON.stringify(input)+' over regex! rx -> 1, _ -> 0 end; }';
    check(source,[[[],want]]);
  }
  const ns=[-(1n<<63n),...Array.from({length:501},(_,i)=>BigInt(i-250)),(1n<<63n)-1n];
  check(fixture,ns.map(n=>[[n],n<0n?7n:42n]));
  const ordered=fixture.replace('-[0-9]+','[0-9]{2}').replace('match<int> s','match<int> first s')
    .replace('ps[2] -> 42,\n    p -> 7','p -> 7,\n    ps[2] -> 42');
  check(ordered,ns.map(n=>[[n],n<0n?0n:n>=10n&&n<=99n?7n:42n]));
  check(fixture.replace('[0-9]+','1*').replace('-[0-9]+','2'),
    [[[12n],0n],[[11n],42n],[[2n],7n]]);
  check(fixture.replace('[0-9]+','10203').replace('-[0-9]+','-9223372036854775808'),
    [[[10203n],42n],[[10204n],0n],[[-(1n<<63n)],7n],[[-(1n<<63n)+1n],0n]]);
  for(const [source,b] of [
    [fixture.replace('");','", "i");'),/E_REGEX_SYNTAX/],
    [fixture.replace('[0-9]+','(?m)a'),/E_REGEX_UNSUPPORTED/],
    [fixture.replace('[0-9]+','^a'),/E_REGEX_SYNTAX/],
    ...['a**','a+++','a???','a{1}*','a}'].map(p=>[fixture.replace('[0-9]+',p),/E_REGEX_SYNTAX/]),
    [fixture.replace('regex! digits','regex!digits'),/E_BANG_KEYWORD_WHITESPACE/],
    [fixture.replace('regex! digits','regex! p'),/E_REGEX_OPERAND/],
    [fixture.replace('ps[2]','ps[3]'),/E_PATTERN_INDEX/],
    [ordered.replace('first s','s'),/E_REGEX_OVERLAP/],
    [ordered.replace('p -> 7,\n    ps[2] -> 42','ps[2] -> 42,\n    p -> 7'),/E_REGEX_UNREACHABLE/],
    [fixture.replace('[0-9]+','(?=a)'),/E_REGEX_UNSUPPORTED/],
    [fixture.replace('[0-9]+','[ab]*a[ab]{10}'),/E_REGEX_(PROOF_)?BUDGET/]
  ])check(source,null,b);
  const projected=fixture.replace('define pub fnc',
    'define fnc pick_pattern(Pattern left, Pattern right): Pattern { return right; }\n'+
    'define fnc keep_pattern(Pattern item): Pattern { return item; }\ndefine pub fnc')
    .replace('ps[2] ->','pick_pattern(ps[1], keep_pattern(ps[2])) ->')
    .replace('p ->','keep_pattern(p) ->');
  check(projected,ns.map(n=>[[n],n<0n?7n:42n]));
  check(projected.replace('ps[1]','ps[3]'),null,/E_PATTERN_INDEX/);
  check(projected.replace('return right;', 'return missing;'),null,/E_PATTERN_RETURN/);
  check(projected.replace('keep_pattern(p)','keep_pattern('.repeat(34)+'p'+')'.repeat(34)),null,/E_REGEX_BUDGET/);
  check(fixture.replace('[0-9]+','\\d+'),null,/E_REGEX_ESCAPE/);
  check(fixture.replace('classify','main'),null,/E_ENTRY/);
  check(fixture+' return 9;',null,/E_REGEX_SYNTAX/);
  const numbers=Array.from({length:5001},(_,i)=>BigInt(i-2500));
  for(const pattern of ['1*|2','(1*|2)3','(1|2)*3','(1?)*2','(1|12)+','1{1,3}2?',
    '1{0,2}2*','[1-3]+','[^1-3]+','-?[0-9]{1,2}','(?:|0)1+','(0|1|2)*','(12|21){1,2}']){
    const oracle=new RegExp('^(?:'+pattern+')$','u');
    check(fixture.replace('[0-9]+',()=>pattern).replace('p -> 7,',''),
      numbers.map(n=>[[n],oracle.test(String(n))?42n:0n]));
  }
  check(Buffer.alloc(65537),null,/E_REGEX_BUDGET/);
  check(Buffer.from([0xff]),null,/MalformedInputException/);
  run('java',['-cp','compiler','Run',...checks.map(c=>c.name)]);
  checks.forEach(inspect);
  assert.equal(comparisons,66555);
  assert.equal(rejected,23);
  const original=readFileSync(join(tmp,files[0]),'utf8');
  writeFileSync(join(tmp,'guest.atto'),fixture);
  assert.match(run('java',['-cp','compiler','Run','--regex-guest-v1','guest.atto','-o',files[0]],'',true).stderr,/FileAlreadyExistsException/);
  assert.equal(readFileSync(join(tmp,files[0]),'utf8'),original);
  writeFileSync(join(tmp,'Driver.java'),`public class Driver {
    public static void main(String[] args)throws Exception {
      var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
      String line;
      while((line=in.readLine())!=null){
        int space=line.indexOf(' ');
        long n=Long.parseLong(line.substring(space+1));
        long result=switch(Integer.parseInt(line.substring(0,space))){
          ${arms.join('\n')}
          default -> throw new IllegalArgumentException();
        };
        System.out.println(result);
      }
    }
  }`);
  run('javac',['-Xlint:all','-Werror','-d','classes','Driver.java',...files]);
  function verify(cmd,args){
    const rows=run(cmd,args,inputs.join('\n')+'\n').stdout.trim().split(/\r?\n/);
    assert.equal(rows.length,comparisons);
    answers.forEach((expected,i)=>assert.equal(rows[i],expected,inputs[i]));
    console.log({cmd,programs,comparisons,rejected});
  }
  verify('java',['-cp','classes','Driver']);
  if(process.argv.includes('--native')){
    run('native-image',['--no-fallback','-Ob','-J-Xmx2500m','--parallelism=2','-cp','classes','Driver','-o','native-guest']);
    verify('./native-guest',[]);
  }
}finally{rmSync(tmp,{recursive:true,force:true});}
