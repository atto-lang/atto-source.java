"""Exercise actual Java DDL CLI and disposable SQLite schema creation."""
import sqlite3
import subprocess
import sys
import tempfile
from pathlib import Path


def require(ok):
    if not ok:
        raise AssertionError('DDL CLI qualification')


def verify(classes):
    source = ('define schema alpha as define table a as pub val int id; pub val String? name; '
              'pub val bool active; pub val float? score; end end\n'
              'define schema beta as define table z as pub val int id; end end\n'
              'sql<schema=alpha>"select id from a";')
    with tempfile.TemporaryDirectory() as root:
        path = Path(root)/'unit.atto'
        path.write_text(source, encoding='utf-8')
        for flags in ([], ['-ea']):
            def run(dialect, schema, status, file=path):
                p = subprocess.run(['java', *flags, '-cp', classes, 'dev.oreslang.compiler.sql.SqlCheckedExportCli',
                                    '--emit-synthetic-ddl', dialect, schema, str(file)], capture_output=True, text=True, timeout=15)
                require(p.returncode == status)
                require(status == 0 or not p.stdout)
                return p.stdout
            ddl = run('sqlite','alpha',0)
            require(ddl == 'CREATE TABLE "a" ("id" INTEGER NOT NULL, "name" TEXT, "active" BOOLEAN NOT NULL, "score" REAL);\n')
            require(run('postgres','alpha',0) == 'CREATE TABLE "a" ("id" BIGINT NOT NULL, "name" TEXT, "active" BOOLEAN NOT NULL, "score" DOUBLE PRECISION);\n')
            require(run('sqlite','beta',0) == 'CREATE TABLE "z" ("id" INTEGER NOT NULL);\n')
            with sqlite3.connect(':memory:') as db:
                db.executescript(ddl)
                require([(r[1],r[2],r[3]) for r in db.execute('pragma table_info(a)')] == [('id','INTEGER',1),('name','TEXT',0),('active','BOOLEAN',1),('score','REAL',0)])
                db.execute('insert into a values(1,null,1,null)')
                for row in [(None,None,1,None),(1,None,None,None)]:
                    try:
                        db.execute('insert into a values(?,?,?,?)',row)
                    except sqlite3.IntegrityError:
                        pass
                    else:
                        raise AssertionError('NOT NULL constraint absent')
                require(db.execute('select count(*) from a').fetchone()[0] == 1)
            run('mysql','alpha',2);run('sqlite','missing',2)
            bad=Path(root)/'bad.atto'
            for contents in (b'\xff', b'x'*65537, b'define schema alpha as end'):
                bad.write_bytes(contents);run('sqlite','alpha',2,bad)
            bad.unlink();run('sqlite','alpha',1,bad)
    print('18 DDL CLI subprocess cases, actual SQLite declaration/NOT NULL controls, PostgreSQL text only')


if __name__ == '__main__':
    verify(sys.argv[1])
