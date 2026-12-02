# Canonical Java Atto Core numeric source

The Java compiler loads the numeric module from
`src/main/resources/dev/oreslang/core/numeric.atto`. Canonical
`atto.core/numeric` imports and supported legacy suffixes resolve to those
same bytes and retain the historical `@ores.core/numeric.ores` code-unit ID.
The parser receives the physical filename `numeric.atto`.

The resource test pins the active package bytes and checks alias resolution.
The namespace guest tests separately execute numeric boundary cases through the
linked Java compiler and reject noncanonical path spellings.
