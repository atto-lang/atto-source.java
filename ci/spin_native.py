#!/usr/bin/env python3
"""Build and execute Spin's original black-box clients against Java Native Image guests."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / "target"
SPIN_HEAD = "9c649ada3250c1076e53b563d4fde1745c56608c"
API = ("truffle-api", "collections", "jniutils", "polyglot", "nativeimage", "word")
GRANT = "--allow-net=127.0.0.1:0"
CHECK = ["--check", "--platform=server"]
RUN = ["--platform=server", GRANT]
SUITES = {
    "server": (["tests/server.atto"], [sys.executable, "-B", "tests/integration.py"]),
    "mixed": (["examples/mixed.atto"], ["bash", "tests/mixed-http.sh"]),
    "render": (["examples/render.atto"], [sys.executable, "-B", "tests/render_dual_mode.py"]),
    "actors": (["examples/unary_http.atto", "examples/serial_concurrent.atto",
                "examples/pooled_http.atto"], ["bash", "tests/actor-profiles-http.sh"]),
    # The second function in this file is an independent sustained pool oracle.
    "sustained": (["tests/sustained-pool-server.atto"], [
        sys.executable, "-B", "-c",
        'import runpy; runpy.run_path("tests/native-pooled-replay.py")["sustained_pool"]()']),
}


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def revision(path):
    def git(*args):
        return subprocess.check_output(["git", "-C", path, *args], text=True).strip()

    require(not git("status", "--porcelain", "--untracked-files=all",
                    "--ignore-submodules=none"), f"dirty source tree: {path}")
    head, tree = git("log", "-1", "--format=%H %T").split()
    return {"head": head, "tree": tree}


def pins(spin):
    inputs = {"compiler": revision(ROOT), "spin": revision(spin)}
    require(inputs["spin"]["head"] == SPIN_HEAD, "unexpected Spin revision")
    for name in ("http-routing", "otel"):
        inputs[name] = revision(spin / "dependencies" / name)
    return inputs


def classpath():
    version, = re.findall(r"<graalvm.version>([\d.]+)</graalvm.version>",
                          (ROOT / "pom.xml").read_text())
    paths = (TARGET / "spin-classpath.txt").read_text().strip().split(os.pathsep)
    api = []
    for dep in API:
        matches = [p for p in paths if Path(p).name == f"{dep}-{version}.jar"]
        require(len(matches) == 1 and Path(matches[0]).is_file(), f"missing or duplicate {dep}")
        api.extend(matches)
    return paths, api


def carrier():
    return TARGET / "native" / ("liboresthread.dylib" if sys.platform == "darwin"
                                else "liboresthread.so")


def build(spin, source, folder):
    folder.mkdir()
    full, api = classpath()
    classes = folder / "classes"
    runtime = str(TARGET / "classes")
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
    entry = subprocess.check_output([
        jdk / "java", "--enable-native-access=ALL-UNNAMED", "-cp",
        os.pathsep.join([runtime, *full]), "dev.oreslang.compiler.HttpRootAotCli",
        spin / source, classes], cwd=spin, text=True).strip()
    require(re.fullmatch(r"dev\.oreslang\.generated\.HttpRoot_[0-9a-f]{64}", entry)
            and (classes / (entry.replace(".", "/") + ".class")).is_file(),
            "compiler did not produce an HTTP guest main")
    # Use only the Graal API jars at image build time. The full Maven classpath is for lowering.
    image_cp = os.pathsep.join([str(classes), runtime, *api])
    subprocess.run([jdk / "native-image", "--no-fallback", "--parallelism=2", "-J-Xmx1g",
                    "-H:+UnlockExperimentalVMOptions", "-H:+EnforceMaxRuntimeCompileMethods",
                    "-H:MaxRuntimeCompileMethods=0", "-H:-UnlockExperimentalVMOptions",
                    "-cp", image_cp, entry, "guest"], cwd=folder, check=True, timeout=600)
    binary = folder / "guest"
    kind = subprocess.check_output(["file", "-b", binary], text=True).strip()
    require(("ELF" in kind or "Mach-O" in kind) and "executable" in kind,
            "native executable required")
    return {"main": entry, "entry_sha256": sha(spin / source), "binary_sha256": sha(binary),
            "kind": kind, "class_count": len(list(classes.rglob("*.class")))}


def launch(args):
    # Called by the unmodified Spin clients, also for their pre-execution check.
    root = Path(os.environ["SPIN_NATIVE_RUN"])
    spin = Path(os.environ["SPIN_NATIVE_SOURCE"])
    receipt = json.loads((root / "build.json").read_text())
    source = Path(args[-1]).resolve().relative_to(spin).as_posix()
    require(args[:-1] in (CHECK, RUN), "only the Spin loopback scope is permitted")
    require(source in receipt["guests"], "guest outside this build")
    guest = receipt["guests"][source]
    binary = root / Path(source).stem / "guest"
    require(sha(spin / source) == guest["entry_sha256"] and
            sha(binary) == guest["binary_sha256"] and sha(carrier()) == receipt["carrier_sha256"],
            "guest source, executable or carrier changed")
    if args[:-1] == CHECK:
        require(pins(spin) == receipt["inputs"], "source revision changed after compilation")
        return
    workers = os.environ["SPIN_NATIVE_CONTROL"]
    require(workers in ("1", "4"), "unexpected control worker request")
    with (root / f"launches-{workers}.txt").open("a") as log:
        print(source, file=log)
    os.execv(binary, [str(binary), f"-Dores.thread.native.path={carrier()}",
                      f"-Dores.runtime.control.parallelism={workers}", GRANT])


def verify(suite, output):
    if suite == "server":
        require(json.loads(output) == dict(checks=144, functional_checks=119,
                                          raw_wire_checks=25, result="PASS"),
                "incomplete HTTP receipt")
    elif suite == "sustained":
        row = json.loads(output)
        elapsed = row.pop("elapsed_seconds")
        require(elapsed > 0 and row == dict(
            fixture="sustained-pool-server.atto", responses=480, shared_created=100,
            shared_reused=20, isolated_created=100, isolated_reused=20, accepted=481,
            completed=481, rejected=0, active=0, result="PASS"), "incomplete pool receipt")
    else:
        marker = {
            "actors": "SPIN_ACTOR_PROFILES_GUEST_PASS unary=8 serial=8 concurrent=8 pooled=16",
            "render": "SPIN_DUAL_RENDER_GUEST_PASS shared=16 isolated=16 exact_pages=32",
            "mixed": "SPIN_MIXED_GUEST_PASS shared=8 isolated=8",
        }[suite]
        require(output.splitlines().count(marker) == 1, f"incomplete {suite} receipt")


def test(spin, folder, suites, sources, workers):
    env = dict(os.environ, ORESLANG_COMPILER=str(Path(__file__).resolve()),
               SPIN_NATIVE_RUN=str(folder), SPIN_NATIVE_SOURCE=str(spin),
               SPIN_NATIVE_CONTROL=str(workers), PYTHONDONTWRITEBYTECODE="1")
    for suite in suites:
        command = SUITES[suite][1]
        result = subprocess.run(command, env=env, cwd=spin, stdout=subprocess.PIPE,
                                text=True, timeout=180)
        (folder / f"{suite}-{workers}.log").write_text(result.stdout)
        print(suite, workers, result.stdout, flush=True)
        result.check_returncode()
        verify(suite, result.stdout)
    launches = (folder / f"launches-{workers}.txt").read_text().splitlines()
    require(sorted(launches) == sorted(sources), "missing or duplicate guest launch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("spin", type=Path, help="clean pinned Spin checkout with submodules")
    parser.add_argument("--suite", choices=SUITES, help="run a single suite for diagnosis")
    options = parser.parse_args()
    spin = options.spin.resolve()
    suites = [options.suite] if options.suite else list(SUITES)
    sources = [src for suite in suites for src in SUITES[suite][0]]
    folder = Path(tempfile.mkdtemp(dir=TARGET, prefix="spin-native-"))
    print("Build directory", folder, flush=True)
    inputs = pins(spin)
    print(json.dumps(inputs), flush=True)
    library = sha(carrier())
    guests = {source: build(spin, source, folder / Path(source).stem) for source in sources}
    require(pins(spin) == inputs and library == sha(carrier()), "build inputs changed")
    receipt = {"inputs": inputs, "carrier_sha256": library, "guests": guests}
    (folder / "build.json").write_text(json.dumps(receipt, indent=2))
    print(json.dumps(receipt), flush=True)
    for workers in (1, 4):
        test(spin, folder, suites, sources, workers)
    require(pins(spin) == inputs, "source changed during test")
    print("SPIN_NATIVE_EXECUTED", ",".join(suites), "control_requests=1,4")


if __name__ == "__main__":
    if sys.argv[1:2] in (["--check"], ["--platform=server"]):
        launch(sys.argv[1:])
    else:
        main()
