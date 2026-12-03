// Bounded abstract scoped enum-case loan reference; not a compiler/runtime refinement proof.
// Two ownership roots, two non-reused epochs, one active immutable case loan.
// Exhaustive reachable-state exploration; no third epoch (bound, not overflow policy).
function run(){
 const initial={alive:[true,true],root:-1,epoch:0};
 const actions=[...Array.from({length:2},(_,root)=>[{op:"begin",root},{op:"move",root}]).flat(),...Array.from({length:2},(_,root)=>[1,2].flatMap(epoch=>["read","take","escape"].map(op=>({op,root,epoch})))).flat(),{op:"end"},{op:"suspend"}];
 const key=s=>JSON.stringify(s);
 function candidate(s,a,mut=""){
   const active=s.root>=0, matches=active&&(mut==="foreignRoot"||s.root===a.root)&&(mut==="staleEpoch"||s.epoch===a.epoch);
   let n={alive:[...s.alive],root:s.root,epoch:s.epoch};
   switch(a.op){
     case "begin": if(active||!s.alive[a.root]||s.epoch===2)return null;n.root=a.root;n.epoch++;break;
     case "move":if(!s.alive[a.root]||(s.root===a.root&&mut!=="moveBorrowed"))return null;n.alive[a.root]=false;break;
     case "read":if(!matches||!s.alive[a.root])return null;break;
     case "take":if(mut!=="takeLoan"||!matches)return null;break;
     case "escape":if(mut!=="escapeLoan"||!matches)return null;break;
     case "suspend":if(active&&mut!=="suspendLoan")return null;break;
     case "end":if(!active)return null;n.root=-1;break;
     default:throw Error("unknown action");
   }return n;
 }
 function oracle(s,a){
   const idle=s.root===-1;
   switch(a.op){
     case "begin":return idle&&s.epoch<2&&s.alive[a.root]?{alive:s.alive,root:a.root,epoch:s.epoch+1}:null;
     case "end":return idle?null:{...s,root:-1};
     case "move":return s.alive[a.root]&&s.root!==a.root?{...s,alive:s.alive.map((v,i)=>i===a.root?false:v)}:null;
     case "read":return !idle&&a.root===s.root&&a.epoch===s.epoch&&s.alive[a.root]?s:null;
     case "suspend":return idle?s:null;
     case "take":case "escape":return null;
     default:throw Error("unknown action");
   }
 }
 const mutants=Object.fromEntries(["foreignRoot","staleEpoch","moveBorrowed","takeLoan","escapeLoan","suspendLoan"].map(m=>[m,0]));
 const states=[initial],seen=new Set([key(initial)]);
 let edges=0,accepted=0,rejected=0;
 for(let i=0;i<states.length;i++){
   const s=states[i];if(s.root>=0&&(!s.alive[s.root]||s.epoch===0))throw Error("active loan lost live root");
   for(const a of actions){
     const expected=oracle(s,a),actual=candidate(s,a);
     if(key(expected)!==key(actual))throw Error("oracle mismatch "+key({s,a,expected,actual}));
     edges++;
     for(const m of Object.keys(mutants))if(key(candidate(s,a,m))!==key(expected))mutants[m]++;
     if(actual===null){rejected++;continue;}
     accepted++;
     if(!seen.has(key(actual))){seen.add(key(actual));states.push(actual);}
   }
 }
 if(Object.values(mutants).some(v=>v===0))throw Error("surviving mutant");
 return {states:states.length,edges,accepted,rejected,mutants};
}
const result = run();
if (JSON.stringify(result) !== "{\"states\":20,\"edges\":360,\"accepted\":52,\"rejected\":308,\"mutants\":{\"foreignRoot\":4,\"staleEpoch\":8,\"moveBorrowed\":8,\"takeLoan\":8,\"escapeLoan\":8,\"suspendLoan\":8}}") throw Error('unexpected coverage');
console.log('ENUM_CASE_LOAN_MODEL_PASS '+JSON.stringify(result));
