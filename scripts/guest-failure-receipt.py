"""Host qualification receipt, not a scheduler replay artifact or attestation."""
import hashlib
import json
import pathlib
import re
import sys
import unittest

WITNESS = b"REPLAY-PASS|capacity\nREPLAY-FAIL|generation\n"
LIMIT = 1024 * 1024


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(obj):
    return (json.dumps(obj, sort_keys=True, separators=(',', ':'), ensure_ascii=True) + '\n').encode('ascii')


def create(head, tree, fixture, library, witnesses):
    if any(not re.fullmatch(r'[0-9a-f]{40}', value) for value in (head, tree)):
        raise ValueError('invalid Git identity')
    if not fixture or not library or max(len(fixture), len(library)) > LIMIT:
        raise ValueError('invalid source input')
    if len(witnesses) != 2 or any(w != WITNESS for w in witnesses):
        raise ValueError('missing or divergent witness')
    payload = {'schema': 'atto.guest-failure-witness/1', 'backend': 'java',
               'execution_mode': 'jvm-launcher', 'source_head': head, 'source_tree': tree,
               'fixture_sha256': digest(fixture), 'library_sha256': digest(library),
               'property_id': 'generation', 'outcome': 'reproduced-failure',
               'attempts': [{'exit': 1, 'witness_sha256': digest(w)} for w in witnesses],
               'scheduler_replay': False, 'full_guest_aot': False}
    return canonical({'payload': payload, 'payload_sha256': digest(canonical(payload))})


def read(path):
    with pathlib.Path(path).open('rb') as stream:
        data = stream.read(LIMIT + 1)
    if len(data) > LIMIT:
        raise ValueError('input exceeds budget')
    return data


class ReceiptTests(unittest.TestCase):
    def test_repeatability(self):
        args = ('a' * 40, 'b' * 40, b'guest', b'library', [WITNESS, WITNESS])
        raw = create(*args)
        self.assertEqual(raw, create(*args))
        obj = json.loads(raw)
        self.assertEqual(obj['payload_sha256'], digest(canonical(obj['payload'])))
        self.assertFalse(obj['payload']['scheduler_replay'])
        self.assertFalse(obj['payload']['full_guest_aot'])
        for i, replacement in enumerate(('c' * 40, 'd' * 40, b'other guest', b'other library')):
            changed = list(args)
            changed[i] = replacement
            self.assertNotEqual(raw, create(*changed))

    def test_reject_invalid(self):
        for args in [('bad', 'b' * 40, b'g', b'l', [WITNESS] * 2),
                     ('a' * 40, 'b' * 40, b'', b'l', [WITNESS] * 2),
                     ('a' * 40, 'b' * 40, b'g', b'l', [WITNESS]),
                     ('a' * 40, 'b' * 40, b'g', b'l', [WITNESS, b'wrong']),
                     ('a' * 40, 'b' * 40, b'g' * (LIMIT + 1), b'l', [WITNESS] * 2)]:
            with self.assertRaises(ValueError):
                create(*args)


if __name__ == '__main__':
    if sys.argv[1:] == ['--self-test']:
        unittest.main(argv=[sys.argv[0]])
    elif len(sys.argv) == 7:
        _, head, tree, fixture, library, first, second = sys.argv
        sys.stdout.buffer.write(create(head, tree, read(fixture), read(library), [read(first), read(second)]))
    else:
        raise SystemExit('usage: guest-failure-receipt HEAD TREE FIXTURE LIBRARY WITNESS1 WITNESS2')
