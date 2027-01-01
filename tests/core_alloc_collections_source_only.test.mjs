// Source-only admission. This is NOT guest compilation or borrow semantics.
import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
const source = path => readFileSync(new URL("../" + path, import.meta.url),"utf8");
const stripComments = text => text.replace(/\/\*[\s\S]*?\*\//g,"").replace(/\/\/[^\n]*/g,"");
const core = ["stdlib/core/convert.atto","stdlib/core/fmt.atto"];
test("core never touches dynamic text, heap, IO or host runtime",()=>{
  for(const path of core){
    const code=stripComments(source(path));
    assert.match(code,/define module [a-z_]+ as/);
    assert.doesNotMatch(code,/\b(?:String|Array|new|arr|codepoints|malloc|alloc|actor|spawn|await|process|stdio|ffi)\b/);
    assert.doesNotMatch(code,/\brt\s+(?:borrow|take|share|copy)\b/);
    assert.match(code,/Result<[^>]+,\s*int>/);
  }
});
test("text-producing methods only appear in alloc tier",()=>{
  for(const path of ["stdlib/alloc/text_convert.atto","stdlib/alloc/text_fmt.atto"]){
    assert.match(stripComments(source(path)),/\bString\b/);
  }
  assert.match(source("stdlib/alloc/text_convert.atto"),/\.codepoints\(\)/);
  assert.match(source("stdlib/alloc/text_fmt.atto"),/pub fnc format_int\(/);
});
test("collection loans are read-only and outputs newly allocated",()=>{
  const code=stripComments(source("stdlib/std/collections.atto"));
  // A plain parameter is a read-only loan.
  assert.match(code,/\(Array<int> values/);
  assert.match(code,/Array<int> left,\s*Array<int> right/);
  assert.doesNotMatch(code,/(?:\bmut\s+|\btake!\s*)Array<int> (?:values|left|right)/);
  assert.doesNotMatch(code,/\b(?:values|left|right)\.(?:set|add|remove|clear|push|pop)\(/);
  assert.doesNotMatch(code,/is_sorted_int\s*\(\s*(?:values|left|right)\s*\)/,
    "do not create implicit nested reborrows of collection inputs");
  assert.doesNotMatch(code,/\brt\s+(?:share|deref)\b/);
  assert.match(code,/new Array<int>\(\)/);
  const bound=code.indexOf("values.size > 4096"), alloc=code.indexOf("new Array<int>()");
  assert.ok(bound>=0&&alloc>bound,"CPU budget must precede allocation");
  assert.match(code,/return Ok\(take! output\)/);
});
test("borrow fixtures are explicitly unexecuted semantic candidates",()=>{
  const manifest=JSON.parse(source("tests/fixtures/core-alloc-ownership/manifest.json"));
  assert.equal(manifest.status,"NOT_EXECUTED");
  for(const item of manifest.cases){
    assert.match(item.path,/^tests\/fixtures\/core-alloc-ownership\/[a-z_]+\.atto$/);
    const program=source(item.path);
    assert.match(program,/define module borrow_fixture as/);
    assert.match(program,/borrow Array<int>/);
    if(item.expected==="reject"){
      assert.equal(item.evidenceRequired,"semantic-ownership-diagnostic");
      assert.notEqual(item.diagnostic,"SYNTAX_ERROR");
    }
  }
});

test("decimal formatter extracts digits by bounded negative subtraction (host model only)",()=>{
  const code=stripComments(source("stdlib/alloc/text_fmt.atto"));
  const decimal=code.slice(code.indexOf("pub fnc format_int("),code.indexOf("pub fnc format_hex_byte("));
  const powers=decimal.match(/val Array<int> powers = \[([^\]]*)\]/)[1].split(",").map(p=>BigInt(p.trim()));
  assert.deepEqual(powers,Array.from({length:19},(_,i)=>-(10n**BigInt(18-i))));
  const steps=[...decimal.matchAll(/if remaining <= power(?: \* (\d))?; do\s+set remaining <- remaining - power(?: \* (\d))?;\s+set digit <- digit \+ (\d);/g)];
  assert.deepEqual(steps.map(m=>[m[1]??"1",m[2]??"1",m[3]]),[8,4,2,1].map(n=>Array(3).fill(String(n))));
  const min=-(1n<<63n),max=(1n<<63n)-1n;
  const model=value=>{
    if(value===0n)return "0";
    let remaining=value>0n?-value:value,result="";
    for(const power of powers){
      let digit=0n;
      if(remaining<=power)for(const step of [8n,4n,2n,1n]){
        const product=power*step;
        assert.ok(product>=min&&product<=max);
        if(remaining<=product){remaining-=product;digit+=step;}
      }
      assert.ok(digit>=0n&&digit<=9n);
      assert.ok(remaining>=min&&remaining<=0n);
      if(digit>0n||result!=="")result+=String(digit);
    }
    return value<0n?"-"+result:result;
  };
  const values=[min,max,0n,1n,-1n];
  for(let p=1n;p<=1000000000000000000n;p*=10n)
    for(const d of [-1n,0n,1n])values.push(p+d,-(p+d));
  let state=1234567n;
  for(let i=0;i<10000;i++){
    state=BigInt.asUintN(64,state*6364136223846793005n+1442695040888963407n);
    values.push(BigInt.asIntN(64,state));
  }
  for(const value of values)assert.equal(model(value),String(value));
});
