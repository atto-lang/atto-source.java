#!/bin/sh
set -eu
: "${ATTO_JS:?Set ATTO_JS to the matching atto-source.js checkout}"
dir=$(dirname "$0")
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
node "$dir/emit.mjs" "$ATTO_JS" "$1" "${ATTO_SELECT_LAYER:-std}" --hosted-jvm > "$tmp/Guest.java" || exit 2
java -XX:ActiveProcessorCount=1 -XX:TieredStopAtLevel=1 "$tmp/Guest.java"
