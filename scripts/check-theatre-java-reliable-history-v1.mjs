import { readFileSync, statSync } from "node:fs";
import { check_java_history, java_tests } from "../models/theatre-java-reliable-history-v1.mjs";
try {
  if (process.argv.length === 3 && process.argv[2] === "--self-test") console.log(JSON.stringify(java_tests()));
  else if (process.argv.length === 3) {
    const file=process.argv[2], stat=statSync(file);
    if (!stat.isFile() || stat.size>1048576) throw Error("invalid fixture file");
    const lines=readFileSync(file,"utf8").trimEnd().split("\n");
    if(lines.length!==8) throw Error("expected eight complete histories");
    const ids=["p","q","ra","blocked","rb","next","ra_second","rb_second","ra_third","rb_third","empty_a","empty_b"];
    const shapes=[["publish","alpha"],["publish","beta"],["read","a"],["publish","blocked"],["read","b"],["publish","next"],["read","a"],["read","b"],["read","a"],["read","b"],["read","a"],["read","b"]];
    for(const [i,line] of lines.entries()){
      const h=JSON.parse(line), r=check_java_history(h);
      if(r.status!=="LINEARIZABLE")throw Error("trial "+i+" "+JSON.stringify(r));
      if(h.channel_capacity!==1||JSON.stringify(h.subscribers)!=='["a","b"]'||JSON.stringify(h.operations.map(o=>o.id))!==JSON.stringify(ids))throw Error("fixture coverage mismatch");
      const [p,q]=h.operations;
      if(!(p.start<q.end&&q.start<p.end))throw Error("missing overlap");
      for(const [j,o] of h.operations.entries()){
        const [kind,arg]=shapes[j];
        if(o.kind!==kind||(kind==="publish"?o.arg.value:o.arg.subscriber)!==arg)throw Error("wrong operation argument");
      }
      if(!p.result.receipt||!q.result.receipt||h.operations[3].result.receipt!==null||
        h.operations[5].result.receipt?.sequence!==3||
        !h.operations.slice(8,10).every(o=>o.result.event?.value==="next")||
        h.operations.slice(10).some(o=>o.result.event!==null))throw Error("missing backlog or drain witnesses");
    }
    console.log("JAVA_HOST_TRACE_FIXTURE_PASS histories=8 operations=96; NOT_COMPILED_GUEST_PARITY");
  } else throw Error("use --self-test or fixture JSONL");
} catch(e){console.error(String(e.message));process.exitCode=1;}
