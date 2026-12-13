"""Actual subprocess tests of opt-in v3 publication and checking."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile


def verify(classes):
    prefix = b'define schema alpha as define table a as pub val int id; end end\n'
    with tempfile.TemporaryDirectory() as temp:
        parent = Path(temp)
        source = parent/'unit.atto'
        cases = 0
        for flags in ([], ['-ea']):
            for n in (0, 1):
                data = prefix + (b'sql<schema=alpha>"select id from a";' if n else b'')
                source.write_bytes(data)
                out = parent/('v3'+str(bool(flags))+str(n))
                old = parent/('v2'+str(bool(flags))+str(n))
                cmd = ['java', *flags, '-cp', classes, 'dev.oreslang.compiler.sql.SqlCheckedExportCli']
                def run(mode, status, root=out, path='unit.atto', pkg='demo'):
                    nonlocal cases
                    p = subprocess.run(cmd+[mode,pkg,path,str(source),str(root)],capture_output=True,text=True,timeout=15)
                    if p.returncode != status: raise AssertionError((p.returncode,p.stdout,p.stderr))
                    cases += 1
                run('--emit-source-bound-strings',0)
                manifest = json.loads((out/'manifest.json').read_bytes())
                digest = hashlib.sha256(data).hexdigest()
                identity = hashlib.sha256(('atto.checked-source-snapshot.v1\natto.checked-source-occurrence.v1\ndemo\nunit.atto\n'+digest+'\n').encode('ascii')).hexdigest()
                if manifest['version'] != 3 or manifest['source'] != identity or len(manifest['entries']) != n:
                    raise AssertionError('source identity or census')
                before = {p.name:p.read_bytes() for p in out.iterdir()}
                run('--check-source-bound-strings',0)
                run('--check-source-bound-strings',1,path='other.atto')
                run('--check-source-bound-strings',1,pkg='other')
                source.write_bytes(data+b' ');run('--check-source-bound-strings',1)
                source.write_bytes(data);run('--check-checked-strings',1)
                run('--emit-checked-strings',0,old)
                run('--check-source-bound-strings',1,old)
                run('--check-checked-strings',0,old)
                run('--emit-source-bound-strings',1)
                if {p.name:p.read_bytes() for p in out.iterdir()} != before: raise AssertionError('bundle changed')
                source.write_bytes(data+b' garbage');run('--check-source-bound-strings',2)
        print(f'{cases} subprocess cases: empty/nonempty, source/package/path drift, downgrade and read-only checks')


if __name__=='__main__':
    verify(sys.argv[1])
