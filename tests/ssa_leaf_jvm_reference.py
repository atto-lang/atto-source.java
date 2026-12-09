#!/usr/bin/env python3
"""Independent Bool/i64 SSA -> Java source -> verified JVM classfiles.
Not production Atto lowering. Requires Python 3 and JDK 21 (or newer compatible JDK).
"""
import itertools
import json
import subprocess
import tempfile
from pathlib import Path

VALUES = [0, 1, -1, 17, -19, -(1 << 63), (1 << 63) - 1, 0x123456789abcdef]


def block(phis, defs, exit):
    return phis, defs, exit


def corpus():
    cases = []
    for c in (0, 1):
        for a, b in itertools.product(VALUES, repeat=2):
            cases.append(('i64', a if c else b, [
                block([], [(40, 'bool', 'const', c), (2, 'bool', 'copy', 40)], ('branch', 2, 1, 2)),
                block([], [(100, 'i64', 'const', a)], ('goto', 3)),
                block([], [(7, 'i64', 'const', b)], ('goto', 3)),
                block([(9, 'i64', [(1, 100), (2, 7)])], [(8, 'i64', 'copy', 9)], ('return', 8))]))
        for a, b in itertools.product((0, 1), repeat=2):
            cases.append(('bool', a if c else b, [
                block([], [(1, 'bool', 'const', c)], ('branch', 1, 1, 2)),
                block([], [(2, 'bool', 'const', a)], ('goto', 3)),
                block([], [(3, 'bool', 'const', b)], ('goto', 3)),
                block([(4, 'bool', [(1, 2), (2, 3)])], [(5, 'bool', 'copy', 4)], ('return', 5))]))
        for c2 in (0, 1):
            cases.append(('i64', 31 if c == c2 else -47, [
                block([], [(1, 'bool', 'const', c), (2, 'bool', 'const', c2), (3, 'i64', 'const', 31), (4, 'i64', 'const', -47)], ('branch', 1, 1, 2)),
                block([], [], ('goto', 3)), block([], [], ('goto', 3)),
                block([(5, 'i64', [(1, 3), (2, 4)]), (6, 'i64', [(1, 4), (2, 3)])], [], ('branch', 2, 4, 5)),
                block([], [], ('return', 5)), block([], [], ('return', 6))]))
    cases.append(('i64', 64, [block([], [(i, 'i64', 'const', i - 63) for i in range(128)], ('return', 127))]))
    cases.append(('bool', 1, [block([], [(0xffffffff, 'bool', 'const', 1)], ('return', 0xffffffff))]))
    return cases


def require(condition):
    if not condition:
        raise ValueError('invalid SSA fixture')


def validate(kind, blocks):
    require(kind in ('bool', 'i64') and 1 <= len(blocks) <= 128)
    kinds = {}; preds = [[] for _ in blocks]; after = []
    for i, (phis, defs, exit) in enumerate(blocks):
        for row in phis + defs:
            v, k = row[:2]
            require(type(v) is int and 0 <= v <= 0xffffffff and v not in kinds and k in ('bool', 'i64'))
            kinds[v] = k
        op = exit[0]; require(op in ('return', 'goto', 'branch'))
        require(len(exit) == (4 if op == 'branch' else 2))
        targets = exit[2:] if op == 'branch' else exit[1:] if op == 'goto' else ()
        require(len(targets) == len(set(targets)))
        for t in targets:
            require(type(t) is int and i < t < len(blocks)); preds[t].append(i)
    require(len(kinds) <= 128 and not blocks[0][0])
    def read(v, k, available): require(v in available and kinds.get(v) == k)
    for i, (phis, defs, exit) in enumerate(blocks):
        require(i == 0 or bool(preds[i]))
        avail = set.intersection(*(after[p] for p in preds[i])) if i else set()
        for v, k, incoming in phis:
            require(sorted(p for p, _ in incoming) == preds[i])
            for p, src in incoming: read(src, k, after[p])
        avail.update(v for v, _, _ in phis)
        for v, k, op, value in defs:
            if op == 'copy': read(value, k, avail)
            else:
                require(op == 'const' and type(value) is int)
                require(value in (0,1) if k == 'bool' else -(1<<63) <= value < (1<<63))
            avail.add(v)
        if exit[0] == 'return': read(exit[1], kind, avail)
        if exit[0] == 'branch': read(exit[1], 'bool', avail)
        after.append(avail)
    return kinds


def interpret(blocks):
    state = {}; pc = 0; pred = None
    for _ in blocks:
        phis, defs, exit = blocks[pc]
        snapshot = {v: state[dict(incoming)[pred]] for v, _, incoming in phis}
        state.update(snapshot)
        for v, _, op, value in defs: state[v] = value if op == 'const' else state[value]
        if exit[0] == 'return': return state[exit[1]]
        target = exit[1] if exit[0] == 'goto' else exit[2] if state[exit[1]] == 1 else exit[3]
        require(pc < target < len(blocks)); pred, pc = pc, target
    raise ValueError('fuel exhausted')


def literal(kind, v):
    if kind == 'bool': return 'true' if v else 'false'
    return f'0x{v % (1 << 64):016x}L'


def method(name, kind, blocks, mutation='none'):
    kinds = validate(kind, blocks)
    java_type = lambda k: 'boolean' if k == 'bool' else 'long'
    loc = lambda v: f'v{v}'
    lines = [f'static {java_type(kind)} {name}() {{', 'int pc=0;']
    lines += [f'{java_type(k)} {loc(v)}={literal(k, 0)};' for v, k in sorted(kinds.items())]
    def edge(i, t):
        return ([f'{loc(v)}={loc(dict(incoming)[i])};' for v, _, incoming in blocks[t][0]] if mutation != 'skip_phi' else []) + [f'pc={t};']
    for i, (_, defs, exit) in enumerate(blocks):
        lines.append(f'if(pc=={i}) {{')
        lines += [f'{loc(v)}={literal(k,value) if op=="const" else loc(value)};' for v,k,op,value in defs]
        op = exit[0]
        if op == 'return': lines.append(f'return {loc(exit[1])};')
        elif op == 'goto': lines += edge(i,exit[1])
        else:
            lines.append(f'if({"!" if mutation=="invert" else ""}{loc(exit[1])}) {{')
            lines += edge(i,exit[2]) + ['} else {'] + edge(i,exit[3]) + ['}']
        lines.append('}')
    return lines + ['throw new AssertionError("fallthrough");', '}']


def run():
    import copy
    cases = corpus(); lines = ['public class LeafCorpus {']; checks = []; mutant_checks = []
    for i, (kind, expected, blocks) in enumerate(cases):
        validate(kind, blocks); require(interpret(blocks) == expected)
        for mut, suffix in [('none','a'),('invert','b'),('skip_phi','p')]: lines += method(f'f{i}{suffix}',kind,blocks,mut)
        exp=literal(kind,expected)
        checks.append(f'for(int j=0;j<16;j++) {{ if(f{i}a()!={exp}) throw new AssertionError("case {i}"); calls++; }}')
        mutant_checks.append(f'if(f{i}b()!={exp}) branch++; if(f{i}p()!={exp}) phi++;')
    lines += ['public static void main(String[] args) {int calls=0,branch=0,phi=0;'] + checks + mutant_checks
    lines += ['if(calls!=2272 || branch!=116 || phi!=120) throw new AssertionError("census");',
              'System.out.println("JVM_LEAF_PASS cases=142 calls="+calls+" branchDetected="+branch+" phiDetected="+phi);','}}']
    bad=[]; first=cases[0]
    for which in range(8):
        k, _, bs=copy.deepcopy(first)
        if which==0: bs[0]=(bs[0][0],bs[0][1],('goto',0))
        elif which==1: bs[3][0][0][2].pop()
        elif which==2: bs[0][1][0]=(40,'bool','const',2)
        elif which==3: bs[0][1][1]=(2,'bool','copy',12345)
        elif which==4: bs[3][1][0]=(9,'i64','copy',9)
        elif which==5: bs[3][0][0][2][0]=(1,7)
        elif which==6: bs[3]=(bs[3][0],bs[3][1],('return',40))
        else: bs[0]=(bs[0][0],bs[0][1],('branch',2,1,1))
        try: method('bad',k,bs)
        except ValueError: bad.append(which)
        else: raise AssertionError(f'malformed fixture {which} admitted')
    with tempfile.TemporaryDirectory() as tmp:
        p=Path(tmp); (p/'LeafCorpus.java').write_text('\n'.join(lines)+'\n')
        subprocess.run(['javac','-Xlint:all','-Werror','LeafCorpus.java'],cwd=p,check=True,timeout=60)
        for mode in ('-Xint','-Xcomp'):
            output=subprocess.check_output(['java','-Xverify:all',mode,'LeafCorpus'],cwd=p,text=True,timeout=90).strip()
            require(output=='JVM_LEAF_PASS cases=142 calls=2272 branchDetected=116 phiDetected=120')
            print(mode,output)
        print(json.dumps({'cases':len(cases),'jvmCalls':2*2272,'classBytes':(p/'LeafCorpus.class').stat().st_size,'malformedRejected':len(bad)}))


if __name__=='__main__': run()
