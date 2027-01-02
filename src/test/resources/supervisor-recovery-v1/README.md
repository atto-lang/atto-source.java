# Supervisor recovery vectors v1

Use each row of `traces.tsv` as a fresh run. Bind the three declarations from
`actors.atto` by name in a trusted host. Parse the named supervisor file and
start its children in source order. Wait for all three to be ready.

At each listed monotonic time in milliseconds, send integer zero to the
current Worker. Its division fails in the guest. Wait for recovery or
termination before advancing time. The columns count initial starts as well
as replacements. One recovery event covers the entire selected span.
Check physical reference changes and send 1 to each survivor to obtain 42.
After escalation, the supervisor must have failed due to restart intensity.
Stop the root and await termination at the end of each case.

Every `reject-*.atto` declaration must fail before registration. This
restricted profile uses unique child types and zero-argument constructors.
The files specify expected observations. Backend results require a separate
execution record. The Java companion executes linked guest handlers under
host CONTROL and does not imply general source hook support.

## Ordered startup and panic decisions

For `nested.atto`, wait for Root readiness and check that Workers, its Worker
and the independent Sink are already ready. Send zero to Worker. Its parent
escalates exactly once. Root replaces Workers and its Worker, retaining the
same Sink. Send 1 to the new Worker to obtain 42. A second failure inside
the window exhausts Root's budget. For `stop.atto`, the same failure leaves
Worker stopped and Sink unchanged, consuming no restart budget.

Both cases use the same linked actor types. Reject cyclic ownership and
unsupported decision symbols before admitting any child.
