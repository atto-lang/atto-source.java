#!/usr/bin/env bash
# Pass a compiler classpath including ListBuildCommandTest. Requires a JDK.
set -euo pipefail
classes=${1:?expected compiler classpath}
java_bin=$(command -v java)
cases=$(cd "$(dirname "$0")/cases" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unset GRAALVM_HOME ATTO_LIST_FRONTEND ATTO_LIST_LLVM_DRIVER
build() {
    java --enable-preview -cp "$classes" dev.oreslang.launcher.ListBuildCommandTest build "$@"
}
for id in LC01 LC02 LC03 LC04 LC05 LC06 LC07 LC30 LC31 flags filter empty_flags pairs shadow nested inferred ownership moved_empty reversed; do
    build "$cases/$id.atto" "$work/$id.jar"
    (
        cd "$work"
        code=0
        env -i "$java_bin" -Xverify:all -jar "$id.jar" 2>"$id.err" || code=$?
        if [[ -s "$id.err" ]]; then cat "$id.err" >&2; exit 1; fi
        expected=42
        if [[ $id == reversed ]]; then expected=1; fi
        echo "$id returned $code"
        test "$code" -eq "$expected"
    )
done
build --list-jar "$cases/pairs.atto" "$work/explicit.jar"
cmp "$work/pairs.jar" "$work/explicit.jar"
python3 - "$work" <<'PY'
from pathlib import Path
import sys, zipfile
for path in Path(sys.argv[1]).glob("*.jar"):
    with zipfile.ZipFile(path) as jar:
        assert sorted(jar.namelist()) == ["Guest.class", "META-INF/MANIFEST.MF"]
        cls = jar.read("Guest.class")
        assert cls[:4] == bytes.fromhex("cafebabe")
        assert all(x not in cls for x in (b"dev/oreslang", b"truffle", b"org/graalvm"))
PY
for pair in LC11:E_LIST_GUARD LC12:E_LIST_ITERABLE LC13:E_LIST_PROJECTION LC14:E_LIST_COMPREHENSION_MIXED LC15:E_LIST_USE_AFTER_MOVE; do
    if build "$cases/${pair%:*}.atto" "$work/rejected.jar" 2>"$work/err"; then exit 1; fi
    grep -F "${pair#*:}" "$work/err"
    test ! -e "$work/rejected.jar"
done
# No LLVM or native tool is configured. A binary output must fail closed.
if build "$cases/pairs.atto" "$work/native" 2>"$work/err"; then exit 1; fi
grep -F GRAALVM_HOME "$work/err"
test ! -e "$work/native"
if build "$cases/reversed.atto" "$work/pairs.jar"; then exit 1; fi
cmp "$work/pairs.jar" "$work/explicit.jar"
test -z "$(find "$work" -name '.list-build-*')"
