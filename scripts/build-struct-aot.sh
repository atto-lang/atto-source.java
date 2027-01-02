#!/usr/bin/env bash
# From the repository root with JDK 21 or later. No Maven or Truffle required.
set -euo pipefail
root=src/main/java/dev/oreslang
out=${1:-target/struct-compiler}
mkdir -p "$out"
java -m jdk.compiler/com.sun.tools.javac.Main -proc:none -d "$out" \
  "$root"/parser/{Token,Lexer,SourceAdmissionV1,RawStringFence,TemplateBoundaries,PipeTemplateText,StructOverloads,ClosedStructLowering}.java \
  "$root"/runtime/OresSymbol.java "$root"/compiler/StructAotCli.java
