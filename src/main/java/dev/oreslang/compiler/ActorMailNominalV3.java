package dev.oreslang.compiler;

import dev.oreslang.runtime.OresSymbol;

/** Canonical logical tags, never runtime authority or code-image receipts. */
final class ActorMailNominalV3 {
    private ActorMailNominalV3() { }

    static OresSymbol type(String packageIdentity, String namespace, String enumName) {
        return tag("atto.mail.v3/type/", packageIdentity, namespace, enumName);
    }

    static OresSymbol variant(String packageIdentity, String namespace,
                              String enumName, String variantName) {
        return tag("atto.mail.v3/variant/", packageIdentity, namespace, enumName, variantName);
    }

    private static OresSymbol tag(String domain, String... parts) {
        StringBuilder name = new StringBuilder(domain);
        for (String part : parts) {
            String canonical = OresSymbol.normalizeAndValidate(part);
            if (part.isBlank() || !part.equals(canonical)) {
                throw new IllegalArgumentException("mail identity requires canonical nonblank components");
            }
            // Length is in UTF-16 code units, as used by Java String.
            name.append(part.length()).append(':').append(part);
        }
        String encoded = name.toString();
        OresSymbol symbol = OresSymbol.process(encoded);
        if (!symbol.name().equals(encoded)) {
            throw new IllegalArgumentException("mail identity changed under Symbol normalization");
        }
        return symbol;
    }
}
