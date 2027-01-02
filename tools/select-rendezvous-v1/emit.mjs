// Emit a self-contained Java 21 source unit from checked select IR.
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

// This adapter allocates on the Java heap and drives a hosted lane.
// The embedding compiler supplies its already resolved target permissions.
export async function compileBody(js, source, target) {
if (target?.layer !== 'std' || target.hostedJvm !== true)
  throw Error('E_JVM_SELECT_TARGET');
const frontend = await import(pathToFileURL(resolve(js, 'src/live-select-compiler-v1.mjs')));
const unit = frontend.lowerLiveSelectV1(source,
  {rendezvous:true, groupRendezvous:true, mixedGroups:true});
if (unit.version !== 1) throw Error('E_JVM_SELECT_IR');

const lines = [];
const emit = s => lines.push('        ' + s + ';');
const num = n => {
  if (!/^-?(0|[1-9][0-9]*)$/.test(String(n))) throw Error('E_JVM_SELECT_LITERAL');
  return String(n);
};
const slot = n => 'v' + num(n);
const literal = n => num(n) + 'L';
let serial = 0;

function receive(key, mir, tree) {
  const fn = tree === null ? 'null' : 'hit -> ' + expr(tree);
  return 'read(' + [literal(key), num(mir.take), fn, ...mir.sources.map(slot)].join(', ') + ')';
}

function expr(node) {
  if (typeof node === 'string') return literal(node);
  const [op, a, b, c] = node;
  switch (op) {
    case 'local': return slot(a);
    case 'handle': return slot(a) + '.handle(' + literal(b) + ')';
    case 'member': return (b === 'bool01' ? 'hit.boolMember(' : 'hit.member(') + num(a) + ')';
    case 'selected': return '(hit.parts().stream().anyMatch(p -> p.ordinal() == ' + num(a) + ') ? 1L : 0L)';
    case 'if': return '(' + expr(a) + ' != 0 ? ' + expr(b) + ' : ' + expr(c) + ')';
    case 'field':
      if (!['key','value','index','version'].includes(b)) throw Error('E_JVM_SELECT_FIELD');
      return slot(a) + '.' + b + '()';
    case 'part': return slot(a) + '.part(' + num(b) + ').' + (c ? 'value' : 'ordinal') + '()';
    case '+': case '-':
      return 'Math.' + (op === '+' ? 'addExact' : 'subtractExact') + '(' + expr(a) + ', ' + expr(b) + ')';
    case 'join': return expr(a) + '.join()';
    case 'start': return 'start(' + slot(a) + ', ' + Boolean(b) + ')';
    case 'static': {
      const plan = 'site' + serial++;
      emit('Plan ' + plan + ' = new Plan()');
      a.forEach(([mir, tree], i) => emit(plan + '.add(' + receive(i, mir, tree) + ')'));
      return 'start(' + plan + ', false)';
    }
    default: throw Error('E_JVM_SELECT_EXPR ' + op);
  }
}

function edit([op, id, key, a, b]) {
  const plan = 'draft';
  switch (op) {
    case 'edit': key.forEach(edit); return;
    case 'enable': emit(plan + '.pause(' + literal(key) + ', false)'); return;
    case 'disable': emit(plan + '.pause(' + literal(key) + ', true)'); return;
    case 'remove_arm': emit(plan + '.dropHandle(' + slot(key) + ')'); return;
    case 'remove': emit(plan + '.drop(' + literal(key) + ')'); return;
    case 'clear': emit(plan + '.reset()'); return;
    case 'after':
      if (a !== '0') throw Error('E_JVM_SELECT_DELAY');
      emit(plan + '.add(read(' + literal(key) + ', 0, null))'); return;
    case 'put': emit(plan + '.add(read(' + literal(key) + ', 1, null, ' + slot(a) + '))'); return;
    case 'send': emit(plan + '.add(send(' + literal(key) + ', ' + slot(a) + ', ' + expr(b) + '))'); return;
    case 'group': emit(plan + '.add(' + receive(key, a, b) + ')'); return;
    default: throw Error('E_JVM_SELECT_EDIT ' + op);
  }
}

for (const node of unit.body) {
  const [op, a, b, c] = node;
  switch (op) {
    case 'let': {
      const init = b === 'Channel' ? 'new Channel(' + num(c[1]) + ')' :
        b === 'SelectPlan' ? 'new Plan()' : expr(c) + (b === 'int' && c[0] === 'join' ? '.value()' : '');
      emit((b === 'int' ? 'long ' : 'var ') + slot(a) + ' = ' + init);
      break;
    }
    case 'write': emit('write(' + slot(a) + ', ' + expr(b) + ')'); break;
    case 'cancel': emit('cancel(' + slot(a) + ')'); break;
    case 'join': emit(expr(node)); break;
    case 'return': emit('return ' + expr(a)); break;
    default:
      lines.push('        {');
      emit('Plan draft = ' + slot(a) + '.copy()');
      edit(node);
      emit(slot(a) + '.publish(draft)');
      lines.push('        }');
      emit('pump()');
  }
}
return lines.join('\n');
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
const [js, input, layer, host] = process.argv.slice(2);
const body = await compileBody(js, readFileSync(input, 'utf8'), {layer, hostedJvm:host === '--hosted-jvm'});
const lane = readFileSync(new URL('Lane.java', import.meta.url), 'utf8');
const guest = `class Guest extends Lane {
    public static void main(String[] args) {
        try {
            System.out.println(new Guest().run());
        } catch (GuestError e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (ArithmeticException e) {
            System.err.println("E_I64_OVERFLOW");
            System.exit(1);
        }
    }
    long run() {
${body}
    }
}
`;
process.stdout.write(lane.replace('// ENTRY_POINT', () => guest));
}
