"""Compile and run the Java frontend, JVM guests and C11 guests from this checkout."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os

MAIN = Path("src/main/java")
TEST = Path("src/test/java/dev/oreslang")
JAVAC = ["java", "-XX:TieredStopAtLevel=1", "-m", "jdk.compiler/com.sun.tools.javac.Main"]
INPUTS = list(range(-12, 21))
MAX = 2**63 - 1

def expected(i, x):
    # Independent oracle. None requires a checked arithmetic fault.
    return [
        2*x+1 if x > 10 else x if x > 0 else 0,
        42 if not x else 7 if x*x > 99 else 3,
        8 if x > 2 else 7 if x > 0 else 6,
        (x+1)*(x+2 if x > 0 else x-2)+3,
        42 if not x else None if x > 0 else 7,
        42 if x == 1 else None if x > 0 else int(x+MAX > 0),
        x+1 if x > 0 else x-1,
        42, 1 if x > 0 else 2, 3 if x > 0 else 5,
        8 if x <= 0 else 9 if x > 2 else 7,
        10 if x != 1 else 11,
        2*x+1 if x > 0 else 4*x,
        10*x+3 if x > 2 else 30+x,
        42 if x == 2 else None if x > 0 else x+MAX,
        5 if x == 0 else max(0, x)+1,
    ][i]

def check(cmd, **kwargs):
    run(cmd, check=True, **kwargs)

def qualify(root):
    classes = root / "classes"
    classes.mkdir()
    # Only the compiler probes use the host dependency closure. The emitted
    # programs below are compiled separately and run with java.base alone.
    deps = root / "dependencies"
    check(["mvn", "-B", "-ntp", "-Dmaven.test.skip=true", "compile",
           "dependency:build-classpath", "-Dmdep.outputFile=" + str(deps)])
    host = os.pathsep.join([str(classes), "target/classes", deps.read_text().strip()])
    check(JAVAC + ["-proc:none", "-classpath", host, "-d", classes,
                   TEST/"PureConditionalProbe.java", TEST/"PureConditionalAotProbe.java"])
    for name in ("PureConditionalProbe", "PureConditionalAotProbe"):
        check(["java", "-cp", host, "dev.oreslang."+name, root])
    java_files = []
    for i in range(16):
        d = root / str(i)
        guest = d/"AttoGuest.java"
        guest.write_text(f"package g{i};\n" + guest.read_text())
        runner = d/"Runner.java"
        runner.write_text(f"package g{i};\n" + """
public class Runner {
    public static void main(String[] args) {
        for (String arg : args) {
            try { System.out.println(AttoGuest.run(Long.parseLong(arg))); }
            catch (ArithmeticException overflow) { System.out.println("overflow"); }
        }
    }
}
""")
        java_files.extend([guest, runner])
        with (d/"guest.c").open("a") as out:
            out.write(r"""
int main(int argc, char **argv) {
    if (argc != 2) return 2;
    printf("%" PRId64 "\n", atto_guest(strtoll(argv[1], NULL, 10)));
    return 0;
}
""")
    # The guest jar has neither compiler classes nor Truffle dependencies.
    # A fallback to the source interpreter must fail compilation or linkage.
    guests = root / "guests"
    guests.mkdir()
    jar = root / "direct-guests.jar"
    check(JAVAC + ["-proc:none", "--limit-modules", "java.base",
                   "-classpath", guests, "-sourcepath", guests, "-d", guests, *java_files])
    check(["jar", "--create", "--file", jar, "-C", guests, "."])
    for i in range(16):
        d = root / str(i)
        oracle = [expected(i,x) for x in INPUTS]
        result = run(["java", "--limit-modules", "java.base", "-cp", jar, f"g{i}.Runner", *map(str,INPUTS)],
                     text=True, capture_output=True, check=True)
        if result.stdout.splitlines() != ["overflow" if v is None else str(v) for v in oracle]:
            raise RuntimeError((i, "JVM", result.stdout, oracle))
        for opt in ["-O1", "-O2"]:
            check([os.getenv("CC","gcc"), "-std=c11", "-Wall", "-Wextra", "-Werror",
                   "-fsanitize=undefined", "-fno-sanitize-recover=all", opt,
                   d/"guest.c", "-o", d/"guest"])
            for x, v in zip(INPUTS, oracle):
                r = run([d/"guest", str(x)], text=True, capture_output=True, timeout=5)
                want = (70,"","ORES_I64_OVERFLOW\n") if v is None else (0,f"{v}\n","")
                if (r.returncode,r.stdout,r.stderr) != want:
                    raise RuntimeError((i,x,opt,r,want))
    print("backend=java mode=direct-jar passed=528; auxiliary C11 UBSan passed=1056")

if __name__ == "__main__":
    with TemporaryDirectory() as tmp:
        qualify(Path(tmp))
