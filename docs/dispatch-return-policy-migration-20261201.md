# December 1 procedural dispatch source migration

The approved target in atto-spec #433/#435 supersedes the November 23 strict-source arm-local void return behavior. This draft changes strict source semantics, not just diagnostics.

* In an ordinary callable, `do match`, `do switch` and blocking `do select` fall through on normal arm completion; explicit return/caret exits the callable.
* Existing strict source that used terminal `return;`, `return void;` or `^ void;` solely to finish an arm must remove that terminal return. Otherwise the same source may skip subsequent caller statements under the new contract. Review/migrate sources before opting into the changed compiler version; do not use a blind textual migration for nested scopes.
* Value match/switch joins, legacy compatibility parsing, detached select return boundaries, and scheduler arbitration are not changed by this patch.
* Mixed nesting of a procedural return within a value-result block remains gated by the existing prefix return restriction pending explicit target/CFG support.
* No automatic source rewrite is performed. Existing strict regression tests are migrated explicitly; other source fixtures and downstream consumers require review. Do not publish this candidate or claim parity until exact-tree compiler and guest tests plus independent approval establish the change.

No JVM, AOT or zero-GC claim is made by this document.
