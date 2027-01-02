"""Run an installed compiler against the pinned common-source guest suite."""
from pathlib import Path
import subprocess
import sys
import tempfile
import re

common, checker, *compiler = sys.argv[1:]
if not compiler:
    raise SystemExit("expected common-source-root checker compiler [arguments...]")
sys.path.insert(0, str(Path(common).resolve() / "shared/state_machine_v1"))
from consume_test import positive, invalid_sources, inputs, expected, require

rows = inputs + [(0,0,0),(2**53+1,0,-2**63),(-2**63,1,2**63-1),(11,1,0)]
command = [*compiler, "--machine-v1", str(Path(checker).resolve(strict=True))]
def emit(source):
    return subprocess.run(command,input=source.encode(),capture_output=True,timeout=60)

units, cases, values, want = [], [], [], []
for i,(source,slot) in enumerate(positive):
    result = emit(source)
    require(result.returncode == 0 and not result.stderr, (i,result))
    text = result.stdout.decode()
    require(text.count("class Machine ") == 1, text)
    units.append(text.replace("class Machine ",f"class Guest{i} "))
    cases.append(f"case {i}: return Guest{i}.entry(a,b,c);")
    for row in rows:
        values.extend(map(str,(i,*row)))
        want.append(str(expected(row,slot)))

invalid = list(invalid_sources())
for i,(source,code) in enumerate(invalid):
    result = emit(source)
    diag = re.fullmatch(r"E_SM_"+re.escape(code)+r" at byte ([0-9]+)\n?",result.stderr.decode())
    require(result.returncode == 1 and not result.stdout and diag and
            int(diag[1]) <= len(source.encode()), (i,code,result))
print(len(invalid),"expected guest rejections")

dispatch = "static long run(int i,long a,long b,long c){switch(i){"+"".join(cases)+"default:return 0;}}"
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    def verify(*args):
        r = subprocess.run([*args,*values],cwd=root,capture_output=True,timeout=120)
        require(r.returncode == 0 and r.stdout.decode().splitlines() == want, (args,r.stderr[:500]))
        print(args[0],len(want),"matching guest results")
    units.append("class Run {"+dispatch+"""public static void main(String[] args) {
        for (int i=0; i<args.length; i+=4)
            System.out.println(run(Integer.parseInt(args[i]),Long.parseLong(args[i+1]),
                Long.parseLong(args[i+2]),Long.parseLong(args[i+3])));
    }}""")
    (root/"Run.java").write_text("\n".join(units))
    subprocess.run(["javac","Run.java"],cwd=root,check=True,timeout=120)
    verify("java","-Xverify:all","-cp",".","Run")
    subprocess.run(["native-image","--no-fallback","-Ob","-cp",".","-o","guest","Run"],
                   cwd=root,check=True,timeout=900)
    verify("./guest")
