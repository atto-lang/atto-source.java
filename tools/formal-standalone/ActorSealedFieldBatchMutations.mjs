import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { execFileSync, spawnSync } from 'node:child_process';

// Compile each intentional single-defect variant in isolation. A compiler error,
// timeout, or arbitrary failing exit is not a successful mutation detection.
const args = process.argv.slice(2);
if (args.length !== 3) throw Error('expected batch, obligation, and differential Java paths');
const [batch, obligation, differential] = args.map(p => resolve(p));
const original = readFileSync(batch, 'utf8');
const mismatch = 'differential disagreement:';
const mutants = [
  ['foreign_identity', '!required.equals(actual) || ', '', 'foreign owner'],
  ['ordinary_contract', ' || !actorContract', '', 'ordinary contract'],
  ['unsealed_attachment', ' || !sealedAttachment', '', 'unsealed attachment'],
  ['duplicate_storage', 'storage.putIfAbsent(field.name(), field) != null', 'storage.putIfAbsent(field.name(), field) != null && false', mismatch],
  ['duplicate_requirement', '!seen.add(req.name()) || ', '', mismatch],
  ['method_collision', ' || methodNames.contains(req.name())', '', mismatch],
  ['uninitialized', ' || !field.initialized()', '', mismatch],
  ['wrong_type', ' || field.type() != req.type()', '', mismatch],
  ['wrong_binding', '|| field.binding() != req.binding()', '', mismatch],
  ['borrowed', ' || req.borrowed()', '', mismatch],
  ['generic', ' || req.generic()', '', mismatch],
  ['mutable_let', '|| (req.binding() == Binding.LET && req.mutableReferent())', '', mismatch],
  ['mutable_result', 'List.copyOf(proofs)', 'proofs', 'mutable proof'],
  ['reverse_proof_order', 'return Optional.of(List.copyOf(proofs));', 'Collections.reverse(proofs); return Optional.of(List.copyOf(proofs));', mismatch],
];
for (const [name, before, after, expected] of mutants) {
  if (original.split(before).length !== 2) throw Error(`nonunique mutation target: ${name}`);
  const dir = mkdtempSync(join(tmpdir(), 'atto-sealed-batch-'));
  try {
    const mutated = join(dir, 'ActorSealedFieldBatch.java');
    writeFileSync(mutated, original.replace(before, () => after));
    execFileSync('javac', ['--release', '21', '-Xlint:all', '-Werror', '-d', dir, mutated, obligation, differential], { timeout: 20000, stdio: 'pipe' });
    const run = spawnSync('java', ['-cp', dir, 'dev.oreslang.types.ActorSealedFieldBatchDifferential'], { encoding: 'utf8', timeout: 20000 });
    if (run.error || run.signal || run.status !== 1 || run.stdout.includes('ACTOR_SEALED_BATCH_DIFFERENTIAL_PASS') ||
        !run.stderr.startsWith(`Exception in thread "main" java.lang.AssertionError: ${expected}`) ||
        !run.stderr.includes('ActorSealedFieldBatchDifferential.')) {
      throw Error(`mutation not cleanly detected: ${name}: ${run.error || run.stderr}`);
    }
    console.log(`SEALED_BATCH_MUTANT_DETECTED ${name}`);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}
console.log(`SEALED_BATCH_MUTATION_PASS detected=${mutants.length}`);
