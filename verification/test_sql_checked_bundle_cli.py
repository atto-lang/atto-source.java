"""Actual subprocess tests for read-only source-to-artifact comparison."""
from pathlib import Path
import subprocess
import sys
import tempfile


def verify(classes):
    source = b'define schema alpha as define table a as pub val int id; end end\nsql<schema=alpha>"select id from a";'
    with tempfile.TemporaryDirectory() as tmp:
        parent = Path(tmp)
        f = parent / 'unit.atto'
        for flags in ([], ['-ea']):
            f.write_bytes(source)
            root = parent / ('ea' if flags else 'normal')
            cmd = ['java', *flags, '-cp', classes, 'dev.oreslang.compiler.sql.SqlCheckedExportCli']
            def run(mode, status, path='unit.atto', dest=root):
                p = subprocess.run(cmd+[mode,'demo',path,str(f),str(dest)],capture_output=True,text=True,timeout=15)
                if p.returncode != status: raise AssertionError((p.returncode,p.stdout,p.stderr))
                return p.stdout
            def check(status, **kw): return run('--check-checked-strings',status,**kw)
            def snapshot(): return {p.name:p.read_bytes() for p in root.iterdir()}
            check(1,dest=parent/'absent')
            run('--emit-checked-strings',0)
            expected = snapshot()
            if 'no engine verification' not in check(0) or snapshot()!=expected: raise AssertionError('read-only claim')
            check(1,path='other.atto')
            for changed in (source+b' ',source.replace(b'int id',b'String? id'),source.replace(b'schema=alpha>',b'schema=alpha,trim=true>')):
                f.write_bytes(changed);check(1)
            f.write_bytes(source+b' broken');check(2)
            f.write_bytes(source)
            for name,data in expected.items():
                p=root/name;p.write_bytes(data+b'!');check(1)
                if p.read_bytes()!=data+b'!': raise AssertionError('unexpected repair')
                p.write_bytes(data)
            extra=root/'extra';extra.write_bytes(b'');check(1);extra.unlink()
            check(0)
            if snapshot()!=expected: raise AssertionError('modified bundle')
    print('26 subprocess cases across Java modes; source drift, artifact drift, read-only controls')


if __name__=='__main__':
    verify(sys.argv[1])
