"""Run with compiled lexer/reporter classpath, atto-index and compiler SHA."""
import hashlib
import json
import subprocess
import sys

classpath, index, sha = sys.argv[1:]
args = ['java', '-cp', classpath, 'LexerDiagnosticsV4', sha]
requests = []
for token in ['throw!', 'raise!', 'panic!', 'copy!!', 'take!', 'move!', 'mut!', 'fail']:
    prefix = 'fnc main() : int {\r\n /* 😀 */ ' + ('rt /* gap */ ' if token == 'fail' else '')
    source = prefix + token + (';' if token == 'fail' else 'x;') + ' }'
    p = subprocess.run(args, input=source.encode(), capture_output=True)
    assert p.returncode == 1 and not p.stderr, p
    report = json.loads(p.stdout)
    expected = dict(unit='main.atto', compiler='atto-source.java', compiler_version='lexer-v4',
                    compiler_git_sha=sha, backend='java', target='jvm',
                    source_sha256=hashlib.sha256(source.encode()).hexdigest())
    item, = report['diagnostics']
    assert item['code'] == ('E_REMOVED_RT_FAIL' if token == 'fail' else 'E_BANG_KEYWORD_WHITESPACE')
    start = len(prefix.encode())
    assert item['primary_span'] == dict(start_byte=start, end_byte=start + len(token))
    requests.append(json.dumps(dict(source=source, report=report, expected=expected)))
for raw in [b'// throw!x', b'throw! x', b'rt failure;', b'trap!=x', b'\xff', b'a'*65537]:
    p = subprocess.run(args, input=raw, capture_output=True)
    assert p.returncode == 2 and not p.stdout, p
out = subprocess.check_output([index, 'diagnostics', 'audit'], text=True, input='\n'.join(requests))
assert json.loads(out)['reports_checked'] == len(requests)
print('8 Java rejection spans and 6 unsupported controls passed')
