"""Host-only checks for the deterministic guest failure witness."""
import pathlib
import re
import sys
import unittest

EXPECTED = b"REPLAY-PASS|capacity\nREPLAY-FAIL|generation\n"
MAX_STREAM = 1024 * 1024


def validate(out, err):
    if len(out) > MAX_STREAM or len(err) > MAX_STREAM:
        raise ValueError("receipt budget exceeded")
    out, err = [re.sub(rb'\x1b\[[0-9;]*m', b'', data) for data in (out, err)]
    passes = [line for line in out.splitlines() if b'REPLAY-PASS' in line]
    if passes != [b'REPLAY-PASS|capacity'] or b'REPLAY-PASS' in err:
        raise ValueError("wrong guest success prefix")
    if b'REPLAY-CONTRACT-DONE' in out + err:
        raise ValueError("unexpected terminal success")
    failures = re.findall(rb'REPLAY-FAIL\|([A-Za-z0-9-]+)', out + b'\n' + err)
    if not failures or set(failures) != {b'generation'}:
        raise ValueError("wrong or absent guest failure identity")
    if (out + err).count(b'REPLAY-FAIL') != len(failures):
        raise ValueError("malformed failure identity")
    return EXPECTED


def read_bounded(path):
    with pathlib.Path(path).open('rb') as stream:
        return stream.read(MAX_STREAM + 1)


class WitnessTests(unittest.TestCase):
    def test_good(self):
        for error in (b'REPLAY-FAIL|generation', b'[ERROR] REPLAY-FAIL|generation\n'):
            self.assertEqual(validate(b'REPLAY-PASS|capacity\n', error), EXPECTED)

    def test_invalid(self):
        good = b'REPLAY-PASS|capacity\n'
        failure = b'REPLAY-FAIL|generation'
        cases = [
            (b'', failure),
            (good + good, failure),
            (good + b'REPLAY-PASS|generation\n', failure),
            (good, b'REPLAY-FAIL|other'),
            (good, failure + b'\nREPLAY-FAIL|other'),
            (good, failure + b'\nREPLAY-FAIL'),
            (good, b'compilation failed'),
            (good + b'REPLAY-CONTRACT-DONE\n', failure),
            (good, failure + b'\nREPLAY-PASS|capacity'),
            (good, b'x' * (MAX_STREAM + 1)),
        ]
        for out, err in cases:
            with self.subTest(out_length=len(out), err_length=len(err)):
                with self.assertRaises(ValueError):
                    validate(out, err)


if __name__ == '__main__':
    if len(sys.argv) == 2 and sys.argv[1] == '--self-test':
        unittest.main(argv=[sys.argv[0]])
    elif len(sys.argv) == 4:
        try:
            witness = validate(read_bounded(sys.argv[1]), read_bounded(sys.argv[2]))
        except (ValueError, OSError) as exc:
            raise SystemExit(str(exc)) from exc
        pathlib.Path(sys.argv[3]).write_bytes(witness)
    else:
        raise SystemExit('usage: witness OUT ERR RESULT | --self-test')
