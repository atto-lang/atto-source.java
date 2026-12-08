#!/usr/bin/env python3
"""Bit-vector model of host result packing, not a proof of JVM/AOT code."""
import ctypes
import ctypes.util
import shutil
import subprocess


def check(query):
    if shutil.which('z3'):
        return subprocess.run(['z3', '-in', '-smt2'], input=query, text=True,
                              capture_output=True, check=True).stdout.strip()
    lib = ctypes.CDLL(ctypes.util.find_library('z3'))
    lib.Z3_mk_config.restype = ctypes.c_void_p
    lib.Z3_del_config.argtypes = [ctypes.c_void_p]
    lib.Z3_mk_context.argtypes = [ctypes.c_void_p]
    lib.Z3_mk_context.restype = ctypes.c_void_p
    lib.Z3_del_context.argtypes = [ctypes.c_void_p]
    lib.Z3_eval_smtlib2_string.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
    lib.Z3_eval_smtlib2_string.restype = ctypes.c_char_p
    cfg = lib.Z3_mk_config()
    ctx = lib.Z3_mk_context(cfg)
    lib.Z3_del_config(cfg)
    try:
        return lib.Z3_eval_smtlib2_string(ctx, query.encode()).decode().strip()
    finally:
        lib.Z3_del_context(ctx)


PREFIX = '''(set-logic QF_BV)
(declare-const status (_ BitVec 32))
(declare-const word (_ BitVec 32))
(define-fun pack () (_ BitVec 64)
  (bvor (bvshl ((_ zero_extend 32) status) (_ bv32 64)) ((_ zero_extend 32) word)))
'''


def prove(label, predicate, expected='unsat'):
    result = check(PREFIX + '(assert ' + predicate + ')\n(check-sat)\n')
    if result != expected:
        raise AssertionError(f'{label}: expected {expected}, got {result}')
    print(f'{label}: {result}')


if __name__ == '__main__':
    prove('status-roundtrip', '(not (= ((_ extract 63 32) pack) status))')
    prove('word-roundtrip', '(not (= ((_ extract 31 0) pack) word))')
    prove('success-is-status-zero', '(xor (= status (_ bv0 32)) (= ((_ extract 63 32) pack) (_ bv0 32)))')
    prove('sign-extension-mutant', '(and (= status (_ bv0 32)) (= word #x80000000) (not (= pack ((_ sign_extend 32) word))))', 'sat')
    print('SLAB_PACK_MODEL_PASS model_only')
