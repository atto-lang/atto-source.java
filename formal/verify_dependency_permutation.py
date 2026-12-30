import hashlib
import json
import sys

ids = ["a/0", "b/0", "c/0"]
source = "fnc a(): int { return 42; }\n"
facts = '{"text":"日本😀\\n"}\n'
sha = lambda s: hashlib.sha256(s.encode("utf-8")).hexdigest()
with open(sys.argv[1], encoding="utf-8") as f:
    rows = [json.loads(line) for line in f]
assert len(rows) == 512
for mask, row in enumerate(rows):
    expected = [[ids[j // 3], ids[j % 3]] for j in range(9) if mask & (1 << j)]
    assert row == {"schema": "atto-index-dependency-evidence-v1", "unit": "src/日本.atto",
                   "source_sha256": sha(source), "facts_sha256": sha(facts), "facts_jsonl": facts,
                   "declarations": ids, "direct_calls": expected, "dependency_complete": False}, mask
print("INDEX_DEPENDENCY_INDEPENDENT_ORACLE_PASS graphs=512")
