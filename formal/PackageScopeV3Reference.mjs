// Portable reference for proposed package-scope v3; not compiler execution.
import { readFileSync } from 'node:fs';
function verify(text) {
  const fail=m=>{throw Error(m)};
  const roots=[["app","shop_app"],["app/vendor/json","json"],["app2","other"]];
  const pinned=[["x/a.atto","p_"+"a".repeat(64)],["x/b.atto","p_"+"a".repeat(64)],["y/a.atto","p_"+"b".repeat(64)]];
  function oracle(unit,mode,order=roots,pins=new Map()) {
    const dirs=unit.split("/");dirs.pop();
    const matches=order.filter(([path])=>path===""||unit.startsWith(path+"/")).sort((a,b)=>b[0].length-a[0].length);
    const owner=matches[0],pin=pins.get(unit);
    const pkg=pin?"pkg:"+pin:owner?"pkg:"+owner[1]:"file:"+unit;
    const rel=owner?dirs.slice(owner[0]===""?0:owner[0].split("/").length):dirs;
    const answer=(kind,key)=>[pkg,kind,key];
    if(mode==="OMIT"||mode==="FILE")return answer("FILE",unit);
    if(pin&&["FOLDER","ROOT","D1","D2"].includes(mode))return answer("REJECT","");
    if(mode==="FOLDER")return answer("FOLDER",rel.join("/"));
    if(mode==="ROOT")return owner?answer("NAMED",owner[1]):answer("FILE",unit);
    if(mode==="NET"||mode==="SHOP")return answer("NAMED",mode==="NET"?"net":"shop_app");
    if(mode==="D1"||mode==="D2"){const depth=Number(mode[1]);return rel.length<depth?answer("REJECT",""):answer("NAMED",rel.slice(-depth).join("."));}
    return fail("unknown mode");
  }
  const lines=text.trimEnd().split("\n");
  if(lines.shift()!=="unit\tpackage_id\tmode\tkind\tkey")fail("header");
  const rows=lines.map(line=>{const v=line.split("\t");if(v.length===4&&v[3]==="REJECT")v.push("");if(v.length!==5)fail("row "+line);return v});
  const same=(a,b)=>a.every((v,i)=>v===b[i]);
  const perms=[[0,1,2],[0,2,1],[1,0,2],[1,2,0],[2,0,1],[2,1,0]];
  const admitted=[],seen=new Set();let reject=0,permutationChecks=0;
  for(const [unit,pkg,mode,kind,key] of rows){
    const id=JSON.stringify([unit,mode]);if(seen.has(id))fail("duplicate row");seen.add(id);
    const expected=[pkg,kind,key];
    for(const p of perms){if(!same(oracle(unit,mode,p.map(i=>roots[i])),expected))fail("vector "+id);permutationChecks++;}
    if(kind==="REJECT")reject++;else admitted.push(expected);
  }
  const label=([pkg,kind,key])=>pkg+"#"+(kind==="NAMED"?key:kind.toLowerCase()+":"+key);
  let equal=0,distinct=0;const mutants={dropPackage:0,dropKind:0,dropKey:0};
  for(const a of admitted)for(const b of admitted){
    const e=same(a,b);if(e!==(label(a)===label(b)))fail("label relation");if(e)equal++;else distinct++;
    if(e!==(a[1]===b[1]&&a[2]===b[2]))mutants.dropPackage++;
    if(e!==(a[0]===b[0]&&a[2]===b[2]))mutants.dropKind++;
    if(e!==(a[0]===b[0]&&a[1]===b[1]))mutants.dropKey++;
  }
  const pinMap=new Map(pinned);const pinRows=pinned.flatMap(([unit,pin])=>["OMIT","FILE","FOLDER","ROOT","NET","SHOP","D1","D2"].map(mode=>({unit,pin,mode,actual:oracle(unit,mode,[],pinMap)})));
  for(const {unit,pin,mode,actual} of pinRows){
    const expected=["FOLDER","ROOT","D1","D2"].includes(mode)?["pkg:"+pin,"REJECT",""]:["OMIT","FILE"].includes(mode)?["pkg:"+pin,"FILE",unit]:["pkg:"+pin,"NAMED",mode==="NET"?"net":"shop_app"];
    if(!same(expected,actual))fail("pinned "+unit+" "+mode);
  }
  const pinAccepted=pinRows.filter(x=>x.actual[1]!=="REJECT");
  let pinnedPairs=0;for(const a of pinAccepted)for(const b of pinAccepted){const expected=a.pin===b.pin&&a.actual[1]===b.actual[1]&&a.actual[2]===b.actual[2];if(expected!==(label(a.actual)===label(b.actual)))fail("pinned pair");pinnedPairs++;}
  const sibling=oracle("app20/net/a.atto","NET");if(sibling[0]!=="file:app20/net/a.atto")fail("root segment");
  if(rows.length!==76||admitted.length!==68||reject!==8||equal!==256||distinct!==4368||Object.values(mutants).some(v=>v===0))fail("inventory or mutation control");
  return {rows:rows.length,permutationChecks,equal,distinct,pinnedRows:pinRows.length,pinnedPairs,mutants};
}
const result = verify(readFileSync(new URL('./package-scope-v3-vectors.tsv', import.meta.url), 'utf8'));
console.log('PACKAGE_SCOPE_V3_PORTABLE_REFERENCE_PASS ' + JSON.stringify(result));
