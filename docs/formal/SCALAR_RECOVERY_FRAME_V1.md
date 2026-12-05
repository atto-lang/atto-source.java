# Scalar recovery frame admission v1 (experimental)

This is a compiler-only logical plan for a closed synchronous single main:
1–8 literal int recovery factories, returning the captured value or terminally
delegating, followed by literal return or explicit raise of a literal Error.
Normal return does not visit any recovery callback. Raised paths visit only a
descending prefix, ending at the newest nondelegating handler. Unhandled raise
rejects rather than being rewritten as a return. All registered captures retire
in the explicit CFG, even if not visited. Capture addresses do not escape the
restricted source shape. The real parser, type and ownership passes precede
extraction. No ordinary throw or caller-chain handling, implicit heap fallback,
panic/cancel handling, cleanup interleaving, or physical allocation is admitted.
The SMT obligations prove integer cursor descent and fixed-cell arithmetic, not
compiler completeness or arbitrary guest behavior. The tests compare bounded
selection with an independent bit-mask oracle and exercise the current JVM
evaluator on the closed source subset. The evaluator does not consume the plan.
