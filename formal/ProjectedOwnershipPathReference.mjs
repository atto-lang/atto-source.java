// Finite reference for canonical static root/path overlap; no dynamic index or implementation claim.
function verify(){
 const roots=[0,1],segments=["f:a","f:b","i:0","i:1"],paths=[];
 for(const root of roots){paths.push({root,parts:[]});for(const a of segments){paths.push({root,parts:[a]});for(const b of segments)paths.push({root,parts:[a,b]});}}
 const alias=(a,b)=>a.root===b.root&&a.parts.slice(0,Math.min(a.parts.length,b.parts.length)).every((v,i)=>v===b.parts[i]);
 const oracle=(a,b)=>{if(a.root!==b.root)return false;let i=0;while(i<a.parts.length&&i<b.parts.length){if(a.parts[i]!==b.parts[i])return false;i++;}return true;};
 let pairs=0,overlap=0,disjoint=0;const mutants={ignoreRoot:0,ignorePrefix:0,eraseSegmentKind:0};
 const kindless=x=>x.startsWith("f:")?x.slice(2)==="a"?"0":"1":x.slice(2);
 for(const a of paths)for(const b of paths){pairs++;const want=oracle(a,b);if(alias(a,b)!==want||alias(b,a)!==want)throw Error("alias mismatch");if(want)overlap++;else disjoint++;
 if(alias({...a,root:b.root},b)!==want)mutants.ignoreRoot++;
 if((a.root===b.root&&JSON.stringify(a.parts)===JSON.stringify(b.parts))!==want)mutants.ignorePrefix++;
 if(alias({...a,parts:a.parts.map(kindless)},{...b,parts:b.parts.map(kindless)})!==want)mutants.eraseSegmentKind++;
 }
 if(pairs!==1764||overlap+disjoint!==pairs||Object.values(mutants).some(x=>x===0))throw Error("coverage");
 return {paths:paths.length,pairs,overlap,disjoint,mutants};
}
console.log(JSON.stringify(verify()));
