"""Run the pinned portable corpus against actual verified class files."""
import json
import pathlib
import subprocess
import sys
import tempfile

compiler = pathlib.Path(sys.argv[1]).resolve()
root = pathlib.Path(sys.argv[2]) / 'conformance'
total = 0
with tempfile.TemporaryDirectory() as temp:
    target = pathlib.Path(temp) / 'ReactiveGuest.class'

    def check(source, case):
        target.unlink(missing_ok=True)
        p = subprocess.run([compiler], input=source.encode(), capture_output=True, timeout=10)
        if case.get('reject'):
            assert p.returncode == 2 and not p.stdout and b'E_REACTIVE_INT:' in p.stderr, case
            return
        assert p.returncode == 0 and p.stdout.startswith(bytes.fromhex('cafebabe')), (case, p.stderr)
        target.write_bytes(p.stdout)
        p = subprocess.run(['java', '-Xint', '-Xverify:all', '-cp', temp, 'ReactiveGuest'],
                           capture_output=True, text=True, timeout=15)
        if case.get('overflow'):
            assert p.returncode != 0 and not p.stdout and 'ArithmeticException' in p.stderr, (case, p)
        else:
            assert p.returncode == 0 and p.stdout == str(case['result']) + '\n', (case, p)

    for spec in sorted(root.glob('reactive-*variants-v1.json')):
        data = json.loads(spec.read_text())
        for case in [{'id': 'base', 'result': 42}] + data['cases']:
            source = (root / data['fixture']).read_text()
            for old, new in case.get('replace', []):
                assert source.count(old) == 1, case
                source = source.replace(old, new)
            check(source, case)
            total += 1
        print(spec.name, total, flush=True)
    assert total == 150, total
    source = (root / 'reactive-projection.atto').read_text()
    for op in ['+', '*']:
        check(source.replace('n + 21', 'n ' + op + ' 9223372036854775807'), {'overflow': True})
    check(' ' * 65537, {'reject': True})
    print('150 shared cases, two checked overflows and source limit passed')
