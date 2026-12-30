package dev.oreslang.binding;

/** Bounded shape-only planning; never authorizes executable lowering. */
public final class MetadataPlanV1 {
    public static final int CAP = 16;
    public enum Type { I64, BOOLEAN, STRING }
    public enum Status { OK, LIMIT, SCHEMA, UNKNOWN, DUPLICATE, TYPE, MISSING }
    public record Slot(String name, Type type, boolean hasDefault) {}
    public record Item(String name, Type type) {}
    public static final class Plan {
        public final Status status;
        public final int supplied, defaults;
        private final int[] mapping;
        private Plan(Status s, int n, int d, int[] m) { status=s; supplied=n; defaults=d; mapping=m; }
        public int slotAt(int i) { if (i<0 || i>=supplied) throw new IndexOutOfBoundsException(); return mapping[i]; }
    }
    private static Plan fail(Status s) { return new Plan(s,0,0,new int[0]); }
    private static boolean alpha(char c) { return c=='_' || c>='a'&&c<='z' || c>='A'&&c<='Z'; }
    private static boolean name(String s) {
        if (s==null || s.isEmpty() || s.length()>128 || !alpha(s.charAt(0)) || s.equals("self") || s.equals("this")) return false;
        for (int i=1;i<s.length();i++) { char c=s.charAt(i); if (!alpha(c) && !(c>='0'&&c<='9')) return false; }
        return true;
    }
    public static Plan build(Slot[] schema, Item[] items, String[] ordinary) {
        if (schema==null || items==null || ordinary==null) return fail(Status.SCHEMA);
        if (schema.length>CAP || items.length>CAP || ordinary.length>CAP) return fail(Status.LIMIT);
        // Snapshot caller-owned arrays. The planner is not a declaration proof.
        schema=schema.clone(); items=items.clone(); ordinary=ordinary.clone();
        if (schema.length==0) return fail(Status.SCHEMA);
        for (int i=0;i<schema.length;i++) {
            Slot s=schema[i];
            if (s==null || !name(s.name()) || s.type()==null) return fail(Status.SCHEMA);
            for (int j=0;j<i;j++) if (s.name().equals(schema[j].name())) return fail(Status.SCHEMA);
            for (String n:ordinary) if (s.name().equals(n)) return fail(Status.SCHEMA);
        }
        int seen=0, defaults=0; int[] map=new int[items.length];
        for (int i=0;i<items.length;i++) {
            Item v=items[i]; if (v==null) return fail(Status.UNKNOWN);
            int j=0; while (j<schema.length && !schema[j].name().equals(v.name())) j++;
            if (j==schema.length) return fail(Status.UNKNOWN);
            int bit=1<<j;
            if ((seen&bit)!=0) return fail(Status.DUPLICATE);
            if (schema[j].type()!=v.type()) return fail(Status.TYPE);
            seen|=bit; map[i]=j;
        }
        for (int j=0;j<schema.length;j++) if ((seen&(1<<j))==0) {
            if (!schema[j].hasDefault()) return fail(Status.MISSING);
            defaults|=1<<j;
        }
        return new Plan(Status.OK,items.length,defaults,map);
    }
    private MetadataPlanV1() {}
}
