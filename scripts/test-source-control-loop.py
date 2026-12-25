#!/usr/bin/env python3
"""Run the checked Atto control-loop fixtures with a JVM or Native Image launcher."""

from contextlib import closing, contextmanager
import http.client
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


@contextmanager
def running_guest(source, opts):
    verified = subprocess.run(launcher + ["--check"] + opts + [str(source)],
                              capture_output=True, text=True, timeout=25)
    assert verified.returncode == 0, verified.stderr
    with tempfile.TemporaryFile(mode="w+") as log:
        guest = subprocess.Popen(launcher + opts + [str(source)], stdout=subprocess.PIPE, stderr=log)

        def errors():
            log.seek(0)
            return log.read()

        try:
            with selectors.DefaultSelector() as selector:
                selector.register(guest.stdout, selectors.EVENT_READ)
                pending = bytearray()

                def output_line():
                    while b"\n" not in pending:
                        assert selector.select(12), (pending, errors())
                        block = guest.stdout.read1(4096)
                        assert block, (pending, errors())
                        pending.extend(block)
                    line, _, rest = pending.partition(b"\n")
                    pending[:] = rest
                    return line.decode().strip()

                yield output_line
            assert guest.wait(timeout=8) == 0, errors()
            assert not pending and not guest.stdout.read(), "unexpected guest output after done"
        finally:
            if guest.poll() is None:
                guest.kill()
                guest.wait(timeout=5)
            guest.stdout.close()


def verify_tcp(budget):
    with tempfile.TemporaryDirectory(prefix="atto-java-cli-proof-") as proof_dir:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        source = pathlib.Path(proof_dir) / "actor_timer_tcp.atto"
        source.write_text((fixtures / source.name).read_text().replace("__TEST_PORT__", str(port)))
        opts = budget + ["--platform=server", "--control-workers=2", f"--allow-net=127.0.0.1:{port}"]
        with running_guest(source, opts) as output_line, socket.socket() as peer:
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


def verify_http(budget):
    def request(method, path, expected_status, body):
        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5)) as client:
            client.request(method, path, headers={"Connection": "close"})
            with client.getresponse() as response:
                assert response.status == expected_status, response.status
                assert response.getheader("X-Atto-Path") == path
                assert response.read() == body

    opts = budget + ["--platform=server", "--allow-net=127.0.0.1:0"]
    with running_guest(fixtures / "http_concurrent_requests.atto", opts) as output_line:
        port = int(output_line())
        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5)) as upload:
            upload.putrequest("POST", "/upload")
            upload.putheader("Content-Length", "11")
            upload.putheader("Connection", "close")
            upload.endheaders(b"hel")
            assert output_line() == "upload-waiting"
            # The health response must arrive while the upload body is incomplete.
            request("GET", "/health", 200, b"healthy")
            upload.send(b"lo world")
            with upload.getresponse() as response:
                assert response.status == 200, response.status
                assert response.getheader("X-Atto-Path") == "/upload"
                assert response.read() == b"hello world"
        request("GET", "/missing", 404, b"not found")
        request("POST", "/stop", 200, b"stopping")
        assert output_line() == "http-stopped:0"

        port = int(output_line())
        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=5)) as client:
            client.request("GET", "/deadline", headers={"Connection": "close"})
            with client.getresponse() as response:
                assert response.status == 504, response.status
                assert response.read() == b""
        assert output_line() == "expired:504"

def verify_actor_tcp_stop(budget):
    with tempfile.TemporaryDirectory(prefix="atto-java-tcp-stop-") as proof_dir:
        with socket.socket() as data_probe, socket.socket() as control_probe:
            data_probe.bind(("127.0.0.1", 0))
            control_probe.bind(("127.0.0.1", 0))
            data_port = data_probe.getsockname()[1]
            control_port = control_probe.getsockname()[1]
        source = pathlib.Path(proof_dir) / "actor_tcp_stop.atto"
        text = (fixtures / source.name).read_text()
        source.write_text(text.replace("__DATA_PORT__", str(data_port))
                              .replace("__CONTROL_PORT__", str(control_port)))
        opts = budget + ["--platform=server",
                         f"--allow-net=127.0.0.1:{data_port}",
                         f"--allow-net=127.0.0.1:{control_port}"]
        with running_guest(source, opts) as output_line:
            assert output_line() == "control-listening"
            with socket.create_connection(("127.0.0.1", control_port), timeout=5) as control:
                assert output_line() == "data-listening"
                with socket.create_connection(("127.0.0.1", data_port), timeout=5) as data:
                    assert output_line() == "reader-armed"
                    control.sendall(b"\x01")
                    assert output_line() == "peer:42"
                    assert output_line() == "reader-stopped"
                    assert data.recv(1) == b"", "STOP must close the data socket before context shutdown"
                    control.sendall(b"\x02")


def label(workers):
    return "Default ROOT budget" if workers is None else f"{workers} ROOT worker(s)"


for policy in ("locality", "fifo"):
    for workers in (None, 1, 2):
        budget = [f"--ready-queue-policy={policy}"]
        if workers is not None:
            budget.append(f"--root-workers={workers}")
        verify_tcp(budget)
        verify_actor_tcp_stop(budget)
        verify_http(budget)
        print(f"{policy}, {label(workers)}: TCP progress, actor TCP STOP, HTTP health, and HTTP deadline")
        check(budget + [str(fixtures / "async_generator.atto")],
              ["first-yield", "consumer-progress", "consumer-cooperated", "producer-resumed",
               "producer-cleanup", "result:19|23|true"])
        check(budget + ["--platform=server", str(fixtures / "trusted_actor_generators/main.atto")],
              ["actors:21|41"])
        check(budget + [str(fixtures / "critical_uncontended.atto")], ["before", "answer:42"])
        check(budget + [str(fixtures / "task_deadlines.atto")],
              ["child-cleanup", "child-retired:1|true|#cancelled", "scope-started:42",
               "scope-cleanup", "scope-retired"])
        check(budget + [str(fixtures / "channel_backpressure.atto")],
              ["submitted", "result:1|2|40", "select-future:42", "await-select:43"])
        check(budget + [str(fixtures / "channel_ready_or_park.atto")],
              ["ready-start", "ready:42", "root-before-empty", "writer-before", "root-after-empty:1",
               "writer-after", "answer:42"])
        check(budget + [str(fixtures / "libraries_resume.atto")], ["library-resumed:42"])
        print(f"{policy}, {label(workers)}: generators, cooperation, critical, deadlines, ready and parked channel transfers, and select")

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
