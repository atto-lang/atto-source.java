"""Subprocess qualification of the standalone Java checked SQL export CLI."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def run(classes):
    main = 'dev.oreslang.compiler.sql.SqlCheckedExportCli'
    source = 'define schema alpha as define table a as pub val int id; end end\nsql<schema=alpha>"select id from a";'
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        f = root / 'unit.atto'
        f.write_text(source, encoding='utf-8')
        for flags in ([], ['-ea']):
            cmd = ['java', *flags, '-cp', classes, main]
            def check(args, status):
                p = subprocess.run(cmd+args, capture_output=True, text=True, timeout=15)
                if p.returncode != status:
                    raise AssertionError((p.returncode, p.stdout, p.stderr))
                return p
            out = root / ('assertions' if flags else 'normal')
            args = ['--emit-checked-strings', 'demo', 'unit.atto', str(f), str(out)]
            if 'Exported 1' not in check(args, 0).stdout:
                raise AssertionError('missing success')
            manifest = json.loads((out/'manifest.json').read_text())
            if manifest['version'] != 2 or len(manifest['entries']) != 1 or len(list(out.iterdir())) != 3:
                raise AssertionError('invalid output')
            check(args, 1)
            check(['--help'], 0)
            check([], 2)
            check(['--unknown', *args[1:]], 2)
            bad = root/'bad'; args[-1] = str(bad)
            f.write_text(source+'broken', encoding='utf-8'); check(args, 2)
            f.write_bytes(b'x'*65537); check(args, 2)
            f.write_bytes(b'\xff'); check(args, 2)
            f.unlink(); check(args, 1)
            if bad.exists(): raise AssertionError('invalid source published')
            f.write_text(source, encoding='utf-8')
        a,b = root/'normal',root/'assertions'
        if {p.name:p.read_bytes() for p in a.iterdir()} != {p.name:p.read_bytes() for p in b.iterdir()}:
            raise AssertionError('mode mismatch')
    print('18 CLI subprocess cases, identical bundles across assertion modes')


if __name__ == '__main__':
    run(sys.argv[1])
