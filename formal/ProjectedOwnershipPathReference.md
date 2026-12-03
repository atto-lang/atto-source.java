# Static ownership paths

A path comprises a stable root identity and typed field or constant-index segments. Two paths overlap when their roots agree and either is a prefix of the other. Different typed sibling segments are disjoint only in this closed non-aliasing abstract tree. Unknown/dynamic indexes, aliasing roots, views, unions and physical storage overlap require separate conservative treatment; this model must not be used to admit those paths. The finite oracle checks all paths of depth 0–2 over two roots and four segments, with root, prefix and segment-kind mutation controls. No compiler refinement or arbitrary-depth proof is claimed.

Run `node formal/ProjectedOwnershipPathReference.mjs`.
