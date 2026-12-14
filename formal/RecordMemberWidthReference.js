// Bounded independent reference model, not compiler or runtime refinement.
// Domain: two nested rows, five exact width spellings, three row modes, six paths.
// Width matching is exact in this abstraction; alias normalization is out of scope.
function recordWidthReference(){
 const widths=["int","i32","i64","f32","f64"], modes=["closed","borrowed","inferred"];
 const paths=[["x"],["y","x"],["y","z"],["missing"],["y","missing"],["x","z"]];
 function project(node,path,mutation){
   for(const key of path){
     if(node.kind!=="row" || (node.mode!=="closed" && mutation!=="ignore-boundary"))return null;
     const next=node.fields[mutation==="wrong-sibling"&&key==="z"?"x":key];
     if(!next)return mutation==="missing-default"?"int":null;
     node=next;
   }
   if(node.kind!=="scalar")return null;
   return mutation==="erase-width"&&["i32","i64"].includes(node.width)?"int":node.width;
 }
 let checks=0,positive=0,negative=0;
 const mutants={"ignore-boundary":0,"wrong-sibling":0,"missing-default":0,"erase-width":0};
 const scalar=width=>({kind:"scalar",width});
 for(const a of widths)for(const b of widths)for(const c of widths)
 for(const rootMode of modes)for(const childMode of modes){
   const row={kind:"row",mode:rootMode,fields:{x:scalar(a),y:{kind:"row",mode:childMode,fields:{x:scalar(b),z:scalar(c)}}}};
   // Independent flattened declaration oracle: only reachable closed-row paths have witnesses.
   const known=new Map();
   if(rootMode==="closed"){known.set("x",a);if(childMode==="closed"){known.set("y.x",b);known.set("y.z",c);}}
   for(const path of paths){
     const expected=known.get(path.join("."))??null;
     const observed=project(row,path,"none");
     if(observed!==expected)throw Error("projection disagreement "+JSON.stringify({a,b,c,rootMode,childMode,path,observed,expected}));
     for(const want of widths){
       checks++;
       const accept=observed!==null&&observed===want;
       const oracle=known.has(path.join("."))&&known.get(path.join("."))===want;
       if(accept!==oracle)throw Error("return-width disagreement");
       if(accept)positive++;else negative++;
     }
     for(const m of Object.keys(mutants))if(project(row,path,m)!==expected)mutants[m]++;
   }
 }
 if(!positive||!negative||Object.values(mutants).some(x=>!x))throw Error("vacuous proof or mutation");
 return {checks,positive,negative,mutants};
}
const result=recordWidthReference();
const expected={"checks":33750,"positive":625,"negative":33125,"mutants":{"ignore-boundary":2750,"wrong-sibling":100,"missing-default":500,"erase-width":250}};
if(JSON.stringify(result)!==JSON.stringify(expected))throw Error('unexpected reference coverage');
console.log('RECORD_WIDTH_REFERENCE_PASS '+JSON.stringify(result));
