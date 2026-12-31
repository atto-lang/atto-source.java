import json
import unittest

import spin_native as runner


class ReceiptTest(unittest.TestCase):
    def test_server_requires_exact_wire_and_functional_counts(self):
        result = {"result": "PASS", "checks": 144, "functional_checks": 119, "raw_wire_checks": 25}
        runner.verify("server", json.dumps(result))
        for key in result:
            with self.subTest(key=key), self.assertRaises(SystemExit):
                runner.verify("server", json.dumps({**result, key: 0}))

    def test_pool_requires_full_retirement_and_both_modes(self):
        result = dict(fixture="sustained-pool-server.atto", responses=480, elapsed_seconds=1,
                      shared_created=100, shared_reused=20, isolated_created=100,
                      isolated_reused=20, accepted=481, completed=481, rejected=0,
                      active=0, result="PASS")
        runner.verify("sustained", json.dumps(result))
        for key in result:
            with self.subTest(key=key), self.assertRaises(SystemExit):
                runner.verify("sustained", json.dumps({**result, key: -1}))

    def test_absent_or_repeated_confirmation(self):
        for suite, marker in (("mixed", "SPIN_MIXED_GUEST_PASS shared=8 isolated=8"),
                              ("actors", "SPIN_ACTOR_PROFILES_GUEST_PASS unary=8 serial=8 concurrent=8 pooled=16"),
                              ("render", "SPIN_DUAL_RENDER_GUEST_PASS shared=16 isolated=16 exact_pages=32")):
            runner.verify(suite, marker)
            for count in (0, 2):
                with self.subTest(suite=suite, count=count), self.assertRaises(SystemExit):
                    runner.verify(suite, (marker + "\n") * count)


if __name__ == "__main__":
    unittest.main()
