#!/bin/sh
# Usage: sh link.sh generated.java executable /absolute/llvm-checkout
set -eu
umask 077
test "$#" -eq 3 || exit 1
case "$3" in /*) ;; *) exit 1;; esac
out=$2
test ! -e "$out" && test ! -L "$out" || exit 1
bundle="$out.session"
mkdir -- "$bundle"
trap 'rm -rf -- "$bundle"' EXIT
# Use the exact local JDK release. JDK 21 has preview FFM, JDK 22+ final FFM.
release=$(java -m jdk.compiler/com.sun.tools.javac.Main -version | cut -d' ' -f2 | cut -d. -f1)
test "$release" -ge 21
java -m jdk.compiler/com.sun.tools.javac.Main --source "$release" --enable-preview -proc:none -d "$bundle" "$1"
"${CC:-cc}" -std=c17 -O2 -fPIC -shared -Wl,-z,defs "$3/native-deps/launch.c" -o "$bundle/libsession.so"
cat > "$bundle/run" <<'RUN'
#!/bin/sh
set -eu
dir=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
bundle="$dir/$(basename "$0").session"
exec java --enable-preview --enable-native-access=ALL-UNNAMED \
    "-Datto.session.library=$bundle/libsession.so" -cp "$bundle" AttoSession "$@"
RUN
chmod 700 "$bundle/run"
ln -- "$bundle/run" "$out"
trap - EXIT
