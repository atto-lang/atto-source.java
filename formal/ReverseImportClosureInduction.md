# Reverse-import closure: finite-graph induction

Scope: the existing IncrementalCompiler reverseDependencies construction and abiQueue loop. The exact extracted Java implementation was checked in #2548 over 355,328 cases. This note proves the abstract worklist algorithm for arbitrary finite graphs; the SMT file checks its pointwise induction obligations, not the entire Java program.

Let V be a finite set of normalized extant units, E a fixed relation where (x,y) means x imports y, D0 the initially dirty set, A the ABI/binding-changed seeds with A subset D0 subset V, and pred(v) = {x in V : (x,v) in E}. Assume the constructed reverse map lists exactly pred(v), all sets use exact identity, and the sequential queue completes each popped vertex's entire predecessor scan. No graph mutation, exception or resource exhaustion during this abstract loop.

Let S be abiAffected, P the ghost set of fully processed vertices, Q the queue. At stable loop heads:

1. A subset S subset V, P subset S, and Q contains each vertex of S minus P exactly once.
2. For every y in P, pred(y) subset S.
3. dirty = D0 union S.
4. For every reverse-closed C subset V containing A, S subset C.

Initialization: S=A, P=empty, Q lists A once, dirty=D0. All invariants follow immediately. In particular #3 follows from A subset D0.

Step: pop v in Q, so v in S minus P. Scan pred(v), adding each importer to dirty and inserting it into S/queue iff not already in S. At the next stable loop head S'=S union pred(v), P'=P union {v}, dirty'=D0 union S'. Newly enqueued vertices are exactly pred(v) minus S. Since Q had no duplicates and v was removed, Q' contains S' minus P' exactly once. Existing processed predecessors remain discovered and all predecessors of v are now discovered. For any C as in #4, v in C and closure of C imply pred(v) subset C; hence S' subset C. These arguments apply to any cardinality and any predecessor iteration order. The SMT file checks local membership implications and the rank step using arbitrary Boolean membership predicates (universally generalizable because the queried vertex variables are arbitrary). The set/queue decomposition is justified here by the explicit sequential insertion rule.

Termination: each iteration adds exactly one previously unprocessed vertex to P; the natural rank |V|-|P| strictly decreases and cannot become negative. At most |V| pops; each predecessor list is traversed at most once. Finite predecessor lists make each iteration terminate. This excludes resource failures and does not assert implementation memory bounds.

At termination Q empty implies P=S. Invariant #2 implies S reverse-closed; #1 contains A; #4 puts S inside every closed superset of A. Thus S is exactly the least reverse-closed superset of A, equivalently all importers with a finite path to any seed, including seeds. The path equivalence follows by induction on path length in one direction and by closure of the finite-path set in the other. Hence dirty = D0 union closure(A). If A empty, no pop occurs and dirty=D0. Cycles, self-edges and repeated paths do not change the argument. If A grows, its least closed superset grows monotonically. Reapplying the same invalidation to an already closed dirty result is idempotent.

Limitations: assumes complete, fixed resolved graph and accurate dirty/ABI classification, exact identity, sequential successful execution, no overflow or allocation failure. Does not prove cache publication, resolver correctness, concurrency, compiler parsing/typechecking, native AOT, GC behavior or sibling-backend refinement. SAT controls illustrate omitted discovery, duplicate enqueue, nondecreasing rank and body-only fanout; they are not executed Java mutants.
