# Serial sequence history induction

For every finite serial history of scalar writes, each slot contains the value
of its last admitted write, or its initial value if no write was admitted to it.
Rejected operations may be removed without changing the final store. There is
no fixed bound on the number of operations in this abstract theorem.

## State and assumptions

The store is a total array from signed 32-bit slot encodings to 64-bit values.
Length is fixed, signed 32-bit, and nonnegative. Inputs are signed 64-bit
integers. A write is admitted iff its original wide index is nonnegative and
less than length. The implementation-shaped transition additionally checks
exact signed narrowing before storing. Writes are atomic and serial; no
resize, alias side effects, exceptions during storage, or concurrency is modeled.

For an arbitrary slot q, ghost state records whether an admitted write has hit
q (`touched`) and the value of the last such write (`last`). The ghost update
uses the original wide index and signed-wide bounds; it does not reuse the
transition's narrowing/admission helper. The invariant is
`state[q] = touched ? last : initial[q]`.

## Induction argument

1. Empty history: state equals initial and touched is false. Obligation 1
   checks the invariant without assumptions on initial values or slot.
2. Admission: obligation 2 proves the narrow transition guard equals the
   independent signed-wide guard for every permitted length and input.
3. Step: assume the invariant for an arbitrary prefix and append one arbitrary
   operation. Obligation 3 refutes every violation after both the store and
   ghost updates. It does not assume the next-state invariant.
4. By induction on natural-number history length, the invariant holds after
   every finite prefix. Because q is an arbitrary unconstrained symbolic slot,
   the result applies pointwise to every slot. The recurrence defining the
   ghost state makes `last` the most recent admitted value for q.
5. Obligation 4 separately checks the no-hit frame step. Obligation 5 proves
   a rejected operation changes neither store nor ghost state. Repeatedly
   deleting rejected steps therefore preserves the final store.

Z3 checks the quantifier-free base, admission and step obligations; the
mathematical induction above assembles them into the finite-history theorem.
This is not a claim that Z3 directly quantified over arbitrary lists of writes.

## Controls and execution

The exact transcript is five `unsat` followed by three `sat` results. The SAT
controls establish an admitted repeated write that changes a slot, expose
unchecked narrowing of 2^32 to zero, and expose remembering the first write
instead of the last. A missing query, UNKNOWN, timeout, or extra solver output
fails the workflow.

Run `z3 -smt2 formal/SequenceWriteHistoryInduction.smt2`.
The source workflow verifies exact checkout and unchanged tracked source.

## Relationship to implementation evidence

`SequenceIndexFrameReference.smt2` retains the single-step frame, diagnostics
precedence and commutation obligations. The new model extends the scalar-store
history claim without replacing that model. Java's 38,416 four-operation
histories, storage-call observations and six guest recovery scenarios provide
separate executed evidence. They do not prove that every Java execution refines
this abstract transition. Catch/finally routing, object identity, ownership,
concurrency, allocation, native AOT and sibling backends remain outside this
SMT theorem.
