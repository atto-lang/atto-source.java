#!/usr/bin/env python3
"""Canonical tuples executed by Graal Native Image host (not full guest AOT)."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

def require(ok, message):
    if not ok:
        raise RuntimeError(message)

def sha(data):
    return hashlib.sha256(data).hexdigest()

def run(binary, *args):
    return subprocess.run([str(binary), *map(str, args)], capture_output=True, timeout=90)

def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("binary", type=Path)
    cli.add_argument("sha256")
    a = cli.parse_args()
    binary = a.binary.resolve(strict=True)
    image = binary.read_bytes()
    require(image[:4] == b"\x7fELF" and sha(image) == a.sha256, "native host identity")
    info = run(binary, "--build-info")
    require(info.returncode == 0 and not info.stderr, info)
    mode = json.loads(info.stdout)
    require(mode.get("build_mode") == "aot"
            and mode.get("guest_execution") == "interpreter-no-jit", mode)
    require(mode.get("full_guest_aot_proven") is False, "unverified full guest AOT claim")
    print("NATIVE_HOST_SHA256", a.sha256, flush=True)
    print("NATIVE_HOST_BUILD_INFO", json.dumps(mode, sort_keys=True), flush=True)
    fixture = Path(__file__).resolve().parents[1] / "src/test/resources/atto/functional-tuple/net-native-tuple-corpus-v1.json"
    raw = fixture.read_bytes()
    require(hashlib.sha1(b"blob " + str(len(raw)).encode() + b"\0" + raw).hexdigest()
            == "d9c3aa4bdb6df10b0a97d384fc5a0d9e7ab09aec", "canonical corpus")
    corpus = json.loads(raw)
    kinds = ("positive", "negative", "overflow")
    require(corpus["schema"] == "atto.net.scalar-tuple-guest.v1", "schema")
    require([len(corpus[k]) for k in kinds] == [13, 8, 2], "inventory")
    require(len({r["id"] for k in kinds for r in corpus[k]}) == 23, "duplicate")
    diagnostics = (
        "E_TUPLE_PATTERN: duplicate or reserved binding",
        "E_TUPLE_PATTERN: exact flat int tuple required",
        "E_TUPLE_PATTERN: singleton requires trailing comma",
        "unknown name '_'",
        "E_TUPLE_PATTERN: exact int source provenance required",
        "unknown name 'missing'",
        "E_TUPLE_PATTERN: typed discard",
        "E_TUPLE_PATTERN: exact int source provenance required",
    )
    flags = ("--mode=aot", "--strict-atto-standalone")
    with tempfile.TemporaryDirectory(prefix="atto-tuple-native-host-") as tmp:
        for kind in kinds:
            for i, row in enumerate(corpus[kind]):
                source = Path(tmp) / (row["id"] + ".atto")
                data = row["source"].encode("utf-8")
                source.write_bytes(data)
                checked = run(binary, *flags, "--check", source)
                if kind == "negative":
                    require(checked.returncode == 1 and not checked.stdout
                            and diagnostics[i].encode() in checked.stderr, (row["id"], checked))
                    result = run(binary, *flags, source)
                    require(result.returncode == 1 and not result.stdout
                            and diagnostics[i].encode() in result.stderr, (row["id"], result))
                else:
                    require(checked.returncode == 0, (row["id"], checked))
                    result = run(binary, *flags, source)
                    if kind == "positive":
                        require(0 <= row["expected"] <= 255, "process status range")
                        require((result.returncode, result.stdout, result.stderr)
                                == (row["expected"], b"", b""), (row["id"], result))
                    else:
                        require(result.returncode == 1 and not result.stdout
                                and b"ORES_I64_OVERFLOW" in result.stderr, (row["id"], result))
                require(source.read_bytes() == data and sha(binary.read_bytes()) == a.sha256,
                        "source or compiler changed")
                print("NATIVE_HOST_TUPLE_PASS", kind, row["id"], sha(data), flush=True)
    print("NATIVE_HOST_TUPLE_CORPUS_PASS positive=13 negative=8 overflow=2")

if __name__ == "__main__":
    main()
