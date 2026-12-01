#!/usr/bin/env python3
"""Run the checked Atto control-loop fixtures with a JVM or Native Image launcher."""

import os
import pathlib
import selectors
import socket
import subprocess
import sys
import tempfile

fixtures = pathlib.Path(__file__).resolve().parents[1] / "src/test/resources/control-loop"
launcher = sys.argv[1:]
if not launcher:
    raise SystemExit("provide the Atto launcher command")


def check(args, expected, env=None):
    result = subprocess.run(launcher + args, capture_output=True, text=True, timeout=25, env=env)
    assert result.returncode == 0, result.stderr
    assert result.stdout.splitlines() == expected, (result.stdout, result.stderr)


def verify_tcp(workers, policy):
    with tempfile.TemporaryDirectory(prefix="atto-java-cli-proof-") as proof_dir:
        proof = pathlib.Path(proof_dir)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        source = proof / "actor_timer_tcp.atto"
        source.write_text((fixtures / source.name).read_text().replace("__TEST_PORT__", str(port)))
        opts = [f"--ready-queue-policy={policy}", "--platform=server",
                "--control-workers=2", f"--allow-net=127.0.0.1:{port}"]
        if workers is not None:
            opts.append(f"--root-workers={workers}")
        verified = subprocess.run(launcher + ["--check"] + opts + [str(source)],
                                  capture_output=True, text=True, timeout=25)
        assert verified.returncode == 0, verified.stderr
        with (proof / "stderr").open("w+") as log:
            guest = subprocess.Popen(launcher + opts + [str(source)], stdout=subprocess.PIPE, stderr=log)
            try:
                with selectors.DefaultSelector() as selector, socket.socket() as peer:
                    selector.register(guest.stdout, selectors.EVENT_READ)
                    pending = bytearray()

                    def output_line():
                        while b"\n" not in pending:
                            assert selector.select(12), (pending, (proof / "stderr").read_text())
                            block = guest.stdout.read1(4096)
                            assert block, (pending, (proof / "stderr").read_text())
                            pending.extend(block)
                        line, _, rest = pending.partition(b"\n")
                        pending[:] = rest
                        return line.decode().strip()

                    assert output_line() == str(port)
                    peer.settimeout(5)
                    peer.connect(("127.0.0.1", port))
                    seen = {output_line() for _ in range(4)}
                    assert seen == {"reader-armed", "timer-resumed", "shared-resumed", "isolated-resumed"}, seen
                    assert output_line() == "progress:19|23|7|8|10|20|30"
                    peer.sendall(b"*")
                    assert peer.recv(1) == b"*"
                    assert peer.recv(1) == b""
                    assert output_line() == "reader-resumed"
                    assert output_line() == "done:1"
                assert guest.wait(timeout=8) == 0, (proof / "stderr").read_text()
                assert not pending and not guest.stdout.read(), "unexpected guest output after done"
            finally:
                if guest.poll() is None:
                    guest.kill()
                    guest.wait(timeout=5)
    print(f"{policy}, {label(workers)}: TCP echo after timer, channel and actor progress")


def label(workers):
    return "Default ROOT budget" if workers is None else f"{workers} ROOT worker(s)"


for policy in ("locality", "fifo"):
    for workers in (None, 1, 2):
        verify_tcp(workers, policy)
        budget = [f"--ready-queue-policy={policy}"]
        if workers is not None:
            budget.append(f"--root-workers={workers}")
        check(budget + [str(fixtures / "async_generator.atto")],
              ["first-yield", "consumer-progress", "consumer-cooperated", "producer-resumed",
               "producer-cleanup", "result:19|23|true"])
        check(budget + ["--platform=server", str(fixtures / "trusted_actor_generators/main.atto")],
              ["actors:21|41"])
        check(budget + [str(fixtures / "critical_uncontended.atto")], ["before", "answer:42"])
        print(f"{policy}, {label(workers)}: generator demand and cleanup, cooperation, and critical entry")

policy_fixture = str(fixtures / "scheduler_policy.atto")
env_policy = os.environ | {"ORES_READY_QUEUE_POLICY": "fifo"}
check([policy_fixture], ["fifo|fifo|fifo|fifo|fifo"], env=env_policy)
check(["--ready-queue-policy=root=fifo,control=locality,shared=fifo,isolated=locality,untrusted=fifo",
       policy_fixture], ["fifo|locality|fifo|locality|fifo"], env=env_policy)
invalid = subprocess.run(
    launcher + ["--ready-queue-policy=root=fifo,root=locality", "--check", policy_fixture],
    capture_output=True, text=True, timeout=25)
assert invalid.returncode == 2 and "duplicate ready queue pool" in invalid.stderr, invalid
print("Mixed policy diagnostics and invalid configuration passed")
