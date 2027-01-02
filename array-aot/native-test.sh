#!/usr/bin/env bash
# Linux x64 CI setup. Use the same JAR for both JVM runs and Native Image.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
tool="$(mktemp -d)"
trap 'rm -rf "$tool"' EXIT
curl --proto '=https' --proto-redir '=https' --fail --show-error --silent --location --retry 3 \
  'https://github.com/graalvm/graalvm-ce-builds/releases/download/graal-25.3.4.1/graalvm-community-jdk-25i3-25.0.4.1_linux-x64_bin.tar.gz' \
  --output "$tool/jdk.tar.gz"
echo "b2bc38d0c4141426eb44d0eefa3cc172c96faf92727d703b61541699128b6fc7  $tool/jdk.tar.gz" | sha256sum --check -
tar -xzf "$tool/jdk.tar.gz" --strip-components=1 -C "$tool"
ATTO_DENSE_NATIVE_IMAGE="$tool/bin/native-image" bash "$root/test.sh" "$@"
