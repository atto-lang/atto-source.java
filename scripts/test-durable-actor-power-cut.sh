#!/usr/bin/env bash
# Cuts the power of a virtual disk while a durable actor writes to it, then
# checks that every command that had a reply is still there.
#
# A killed process keeps what the kernel has buffered. Here the disk starts to
# fail every request at a random moment, and the file system is unmounted
# before the disk comes back, so everything that was only buffered is lost. A
# disk that lies about flushing its own cache is not simulated.
#
# Needs root on Linux, and DurableBankOwnerMain on the class path.
# usage: test-durable-actor-power-cut.sh CLASSPATH COMPILED_ACTOR_DIRECTORY [CUTS]
set -euo pipefail
classpath=$1 actor=$2 cuts=${3:-20}
name=atto-power-$$ work=$(mktemp -d) owner_pid=
mount=$work/mount
mkdir "$mount"
truncate -s 256M "$work/disk.img"
loop=$(losetup --find --show "$work/disk.img")
sectors=$(blockdev --getsz "$loop")

disk() { # disk on|off: later requests succeed, or all fail. Nothing is flushed.
  local table="0 $sectors linear $loop 0"
  [ "$1" = on ] || table="0 $sectors error"
  dmsetup suspend --noflush --nolockfs "$name"
  dmsetup load "$name" --table "$table"
  dmsetup resume "$name"
}
stop_owner() {
  [ -z "$owner_pid" ] && return
  kill -9 "$owner_pid" 2>/dev/null || true
  wait "$owner_pid" 2>/dev/null || true
  owner_pid=
}
cleanup() {
  stop_owner
  umount "$mount" 2>/dev/null || true
  dmsetup remove --retry "$name" 2>/dev/null || true
  losetup -d "$loop" 2>/dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT
trap '' PIPE # Writing to an owner that has stopped is an ordinary error here.

fail() { echo "FAIL cut $cut: $*"; tail -5 "$work/owner.err"; exit 1; }
start_owner() {
  [ -p "$work/in" ] || mkfifo "$work/in" "$work/out"
  java -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -cp "$classpath" \
    dev.oreslang.runtime.persistence.DurableBankOwnerMain "$database" "$actor" \
    <"$work/in" >"$work/out" 2>"$work/owner.err" &
  owner_pid=$!
  exec 3>"$work/in" 4<"$work/out"
}
hear() { line=; read -r -t 60 line <&4 || true; }
amount() { echo $((1 + $1 % 7)); }
# The event type takes the first version, so the version is one more than the number of commands.
version() { [ "$1" = 0 ] && echo 0 || echo $(($1 + 1)); }

dmsetup create "$name" --table "0 $sectors linear $loop 0"
mkfs.ext4 -q "/dev/mapper/$name"
mount "/dev/mapper/$name" "$mount"

total=0 unanswered=0
for ((cut = 1; cut <= cuts; cut++)); do
  # Every second cut uses a new database, so creating the files is tested too.
  if ((cut % 2)); then database=$mount/bank-$cut.sqlite replied=0 balance=0; fi
  start_owner
  hear
  [ "$line" = "READY version=$(version $replied) balance=$balance" ] || fail "after a clean start: '$line'"
  ( sleep "0.$(printf %03d $((RANDOM % 700)))"; disk off ) &
  cutter=$!
  while true; do
    next=$((replied + 1)) change=$(amount $((replied + 1)))
    echo "apply op-$next $change" >&3 2>/dev/null || break
    hear
    [ "$line" = "REPLY op-$next version=$(version $next) balance=$((balance + change))" ] || break
    replied=$next balance=$((balance + change)) total=$((total + 1))
  done
  case $line in REPLY*) fail "wrong reply '$line'" ;; esac
  wait "$cutter"
  exec 3>&- 4<&-
  stop_owner
  umount "$mount"
  disk on
  mount "/dev/mapper/$name" "$mount"

  # The command without a reply is stored completely or not at all.
  start_owner
  hear
  stored=false
  if [ "$line" = "READY version=$(version $next) balance=$((balance + change))" ]; then stored=true unanswered=$((unanswered + 1))
  elif [ "$line" != "READY version=$(version $replied) balance=$balance" ]; then
    fail "$replied commands had a reply, balance $balance, but the new owner says '$line'"
  fi
  echo "apply op-$next $change" >&3
  hear
  balance=$((balance + change)) replied=$next total=$((total + 1))
  expected="REPLY op-$next version=$(version $next) balance=$balance"
  [ $stored = false ] || expected="DUPLICATE op-$next version=$(version $next)"
  [ "$line" = "$expected" ] || fail "wrong retry '$line'"
  exec 3>&- 4<&-
  wait "$owner_pid"
  owner_pid=
done
echo "power cuts=$cuts commands=$total stored-without-reply=$unanswered: nothing lost or repeated"
