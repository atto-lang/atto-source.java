package atto.buffer;

/** Build tool only. The emitted entry contains constants and one typed call.
 * Neither the Atto frontend nor a class loader is needed by the guest. */
public final class EmitBuffer {
    public static void main(String[] args) throws Exception {
        var plan = BufferPlan.lower(args);
        System.out.print("""
            package atto.buffer;

            public final class BufferGuest {
                public static void main(String[] grant) throws Exception {
                    byte[] result = BufferHost.invoke("%s", "%s", "%s", grant);
                    BufferHost.publish(result);
                }
            }
            """.formatted(plan.module(), plan.symbol(), plan.digest()));
        if (System.out.checkError()) throw new java.io.IOException("E_NATIVE_EMIT");
    }
}
