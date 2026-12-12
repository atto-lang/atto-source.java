// Closed reference algebra, not compiler refinement. E is absence, D is duplicate.
// For any finite word, summarize by zero, one (its nominal type), or >=2 clauses.
// Concatenation: empty is identity, any two nonempty summaries imply duplicate.
// The exhaustive associativity and identity checks establish the monoid laws
// over the closed three-type alphabet; induction on word length establishes
// equivalence to counting clauses, not Java parsing or arbitrary type equality.
// Nesting requires independent summaries; the leak mutant deliberately violates it.
const E="empty",D="duplicate",types=["int","bool","List<int>"],S=[E,...types,D];
const join=(a,b)=>a===E?b:b===E?a:D;
const verdict=(s,t)=>s===D?"duplicate":s===E||s===t?"ok":"mismatch";
let triples=0,identities=0,words=0,decisions=0,splits=0;
const mutants={lastWins:0,clearDuplicate:0,leakOuter:0};
for(const a of S){
 if(join(a,E)!==a||join(E,a)!==a)throw Error("identity");identities+=2;
 for(const b of S)for(const c of S){if(join(join(a,b),c)!==join(a,join(b,c)))throw Error("assoc");triples++;}
}
const alphabet=[E,...types];
function walk(w){
 const written=w.filter(t=>t!==E),expected=written.length===0?E:written.length===1?written[0]:D;
 const actual=w.reduce(join,E);if(actual!==expected)throw Error("summary");words++;
 for(const t of types){const exp=written.length>1?"duplicate":written.length===1&&written[0]!==t?"mismatch":"ok";if(verdict(actual,t)!==exp)throw Error("verdict");decisions++;}
 for(let k=0;k<=w.length;k++){const left=w.slice(0,k).reduce(join,E),right=w.slice(k).reduce(join,E);if(join(left,right)!==expected)throw Error("split");splits++;}
 if(w.reduce((a,b)=>b===E?a:b,E)!==expected)mutants.lastWins++;
 if(w.reduce((a,b)=>a===D?E:join(a,b),E)!==expected)mutants.clearDuplicate++;
 for(const outer of types)if(join(outer,actual)!==actual)mutants.leakOuter++;
 if(w.length<8)for(const x of alphabet)walk([...w,x]);
}
walk([]);if(Object.values(mutants).some(n=>!n))throw Error("mutant survived");
const result={triples,identities,words,decisions,splits,mutants};
const expected={triples:125,identities:10,words:87381,decisions:262143,splits:757305,mutants:{lastWins:87264,clearDuplicate:64008,leakOuter:351}};
if(JSON.stringify(result)!==JSON.stringify(expected))throw Error("unexpected inventory");
console.log(JSON.stringify(result));
