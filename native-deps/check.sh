#!/bin/sh
set -eu
test "$#" -eq 3 || exit 1
llvm=$1
abi=$2
manager=$3
here=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir -m700 store db
manifest=$work/.atto.pkg.toml
src=$work/main.atto
image=$abi/build/archive_store.so
helper=$abi/build/pinned
digest=$(sha256sum "$image" | cut -d' ' -f1)
cat > "$manifest" <<END
schema_version="1"
[project]
name="java_session"
version="1"
root="."
[entrypoints]
main="main.atto"
[native]
archive_store="$digest"
END
cat > "$src" <<'END'
import store from "native:archive_store";
pub fnc main(Bytes payload): int {
    const db = store.open_blocking();
    defer db.close();
    const stmt = db.prepare_verify_blocking();
    defer stmt.close();
    const int row = db.append_blocking(payload);
    return stmt.verify_blocking(row, payload);
}
END
deny() {
    if "$@" > "$work/out" 2>"$work/err"; then exit 1; fi
    test ! -s "$work/out"
}
emit() {
    sh "$here/../driver" --native-session-v1 "$1" archive_store session_blocking "$digest" "$src"
}
deny emit tenant
emit regular > "$work/guest.java"
sh "$here/link.sh" "$work/guest.java" "$work/guest" "$llvm"
"$manager" "$manifest" --profile regular --allow-native archive_store "$digest" --host "$helper" "$work/store" install "$image"
cd db
guest() {
    "$work/guest" "$1" archive_store session_blocking "$2" "$manager" "$manifest" "$helper" "$work/store" "$3"
}
printf '\000\377\200\000' > "$work/payload"
deny guest tenant "$digest" 4 < "$work/payload"
deny guest regular "${digest}0" 4 < "$work/payload"
deny guest regular "$digest" 3 < "$work/payload"
test "$(guest regular "$digest" 4 < "$work/payload")" = 4
test "$(guest regular "$digest" 0 < /dev/null)" = 0
echo "Java FFM session passed with binary and empty inputs"
