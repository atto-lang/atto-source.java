import os
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from supervised_actor_aot import generate, CompileError


class LifecycleTests(unittest.TestCase):
    def test_explicit_owner_and_bindings(self):
        source = (ROOT / "tools/supervised/ordinary.atto").read_text()
        for before, after in (
            (" under workers", ""),
            ("under workers", "under other"),
            ("under workers", "under workers under workers"),
            ("under workers", "with { supervisor = workers; supervisor = workers; }"),
            ("ActorMail<int>", "ActorMail<bool>"),
            ("val reply =", "val worker ="),
            ("41", "9223372036854775807"),
            ("self.end();", ""),
            ("worker.send", "other.send"),
            ("worker.get_done", "worker.get_ready"),
            ("mail.value", "other.value"),
        ):
            self.assertIn(before, source)
            with self.subTest(before=before, after=after), self.assertRaises(CompileError):
                generate(source.replace(before, after))
        self.assertIn("Math.addExact(mail, 1L)", generate(source))

    def test_terminal_bounds_and_forwarding(self):
        source = (ROOT / "tools/supervised/siblings.atto").read_text()
        self.assertIn("child1.send(reply0,", generate(source))
        with self.assertRaisesRegex(CompileError, "E_REPLY_BINDING"):
            generate(source.replace("intermediate.value", "result.value"))
        with self.assertRaisesRegex(CompileError, "E_OVERFLOW"):
            generate(source.replace("28", "9223372036854775800"))
        for name in ["cpu", "gpu", "quantum"]:
            with self.assertRaisesRegex(CompileError, "E_NAME"):
                generate(source.replace("intermediate", name))

    @unittest.skipUnless(os.environ.get("ATTO_TEST_JVM") == "1", "requires JDK 21+")
    def test_hosted_admission(self):
        base = ROOT / "tools/supervised"
        for name, cap, code, output, diagnostic in [
            ("siblings", "1", 1, b"", b"E_SPAWN_QUOTA\n"),
            ("siblings", "2", 0, b"42", None),
            ("ordinary", "01", 1, b"", b"E_SPAWN_POLICY\n"),
            ("counter", "1", 0, b"742", None),
        ]:
            with self.subTest(name=name, cap=cap):
                run = subprocess.run(["bash", base / "run.sh", base / (name + ".atto")],
                    env={**os.environ, "ATTO_WORKERS_MAX_CHILDREN": cap},
                    capture_output=True, timeout=90)
                self.assertEqual((run.returncode, run.stdout), (code, output), run.stderr)
                if diagnostic:
                    self.assertEqual(run.stderr, diagnostic)

    def test_counter_supervisor_selection(self):
        source = (ROOT / "tools/supervised/counter.atto").read_text()
        grouped = "with { supervisor = workers; }"
        self.assertIn("under workers", source)
        self.assertEqual(generate(source), generate(source.replace("under workers", grouped)))
        for invalid in ("", "under other", "under workers " + grouped,
                        "with { supervisor = workers; supervisor = workers; }"):
            with self.subTest(invalid=invalid), self.assertRaises(CompileError):
                generate(source.replace("under workers", invalid))

    def test_eight_and_nine(self):
        source = (ROOT / "tools/supervised/ordinary.atto").read_text()
        for count in (8, 9):
            code = source.split("val worker")[0]
            for i in range(count):
                code += f"val w{i} = spawn A1() under workers; await w{i}.get_ready();"
            for i in range(count):
                arg = f"r{i-1}.value" if i else "0"
                code += f"w{i}.send({arg}); val r{i} = (await w{i}.outputs.next()).value.unwrap();"
            code += f"stdio.stdout.write(r{count-1}.value);"
            code += "".join(f"await w{i}.get_done();" for i in range(count)) + "return; }"
            if count == 8:
                self.assertEqual(generate(code).count("workers.spawn("), 8)
            else:
                with self.assertRaisesRegex(CompileError, "E_CHILD"):
                    generate(code)


if __name__ == "__main__":
    unittest.main()
