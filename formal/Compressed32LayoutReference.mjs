// Independent compressed-reference representation contract; no allocator or ownership proof.
const U=0xffffffffn, span=U*8n;
function encode(offset){if(offset<0n||offset>(U-1n)*8n||offset%8n!==0n)return null;return offset/8n+1n}
function decode(word,capacity,bytes){if(word<=0n||word>U||capacity<0n||capacity>span||bytes<=0n)return null;const o=(word-1n)*8n;return o<=capacity&&bytes<=capacity-o?o:null}
const words=[0n,1n,2n,0x0fffffffn,0x10000000n,0x10000001n,0x1fffffffn,0x20000000n,0x20000001n,0x7fffffffn,0x80000000n,0xfffffffen,U,U+1n,-1n];
const sizes=[-1n,0n,1n,7n,8n,9n,64n,0x100000000n,span,span+1n];
let checked=0,accepted=0,rejected=0,roundTrips=0;
for(const w of words){const o=(w-1n)*8n;
 if(w>0n&&w<=U){if(encode(o)!==w)throw Error("roundtrip");roundTrips++}
 for(const cap of [-1n,0n,1n,0x7fffffffn,0x80000000n,0x100000000n,span,span+1n,o-1n,o,o+1n,o+8n])for(const bytes of sizes){
 const expected=w>0n&&w<=U&&cap>=0n&&cap<=span&&bytes>0n&&o+bytes<=cap?o:null;
 const got=decode(w,cap,bytes);if(got!==expected)throw Error("bounds");checked++;if(got===null)rejected++;else accepted++;
 }}
if(encode(0n)!==1n||encode(span)!==null||encode(1n)!==null||decode(0x20000000n,0x100000000n,8n)!==0xfffffff8n)throw Error("boundary");
console.log(JSON.stringify({checked,accepted,rejected,roundTrips}));
