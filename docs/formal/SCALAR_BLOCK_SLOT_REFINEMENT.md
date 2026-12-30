# Scalar block storage refinement: abstract proof obligations

Scope: the synchronous call-free i64 block profile of Java #2754, #2757 and #2759. This is an informal inductive proof of the abstract algorithm, with a finite independent edge-copy model. It is not a mechanized proof of Java/C translation, CPU stack bytes, suspension, or heap ownership.

## Slot invariant

At each instruction boundary, every already-defined value with a future use is stored in its assigned cell; simultaneously live distinct values occupy distinct cells. For the base case, parameters are assigned distinct cells. At instruction i, both operands must have been defined and remain live until their reads. Checked arithmetic reads them before writing; an arithmetic failure returns before any guest result is published. A successful result may use a cell whose previous owner has last-use <= i. That owner has no future read after the operands are evaluated, so replacing it preserves the invariant for all other live values. If no eligible cell exists, allocate an unused logical cell. Induction over the finite verified instruction sequence establishes that all operand and return reads recover their SSA values. A dead checked result still executes, so eliminating its later reads does not eliminate a possible trap.

## Edge invariant

For a selected edge, let S be the predecessor cell snapshot and let f(i) identify each incoming argument's predecessor cell or literal. First compute scratch[i] = S[f(i)] (or the literal) for every i, without changing any predecessor cell. Then assign destination parameter cell i from scratch[i]. Induction on the staging and write loops establishes that every target parameter equals the corresponding predecessor value, even if f repeats a source or destinations overlap sources. Nonselected edges perform no writes. Because the verified graph is acyclic, induction in forward topological order establishes the block boundary invariant. Terminal liveness conservatively includes every possible selected edge argument, so the source values survive until the edge.

The finite reference tests arities 0..5, source inventories 1..5, all source maps (including repeats), distinct symbolic values, and four incorrect copy schemes. It does not implement the production allocator or model runtime authority. Check via node formal/ScalarBlockParallelCopyReference.mjs.

## Remaining correspondence

Prove the emitted C argument evaluation and checked arithmetic conform to the abstract read-before-write step; verify that all branch capture maps preserve original linked-MIR operands; measure stack usage including ABI alignment, call frames and spill slots; prove heap/continuation placement separately. Never treat a logical payload-byte bound as a complete physical stack reservation.
