import assert from 'node:assert/strict';
import {writeFile} from 'node:fs/promises';
import {selectorCases} from './conditional-return-selector-corpus.mjs';
const [path,...rest]=process.argv.slice(2);
assert.ok(path&&!rest.length);
const cases=selectorCases();
assert.equal(cases.length,318);
await writeFile(path,cases.map(c=>[c.id,c.expect,c.expectedReturn??'-',Buffer.from(c.source,'utf8').toString('base64')].join('\t')).join('\n')+'\n');
