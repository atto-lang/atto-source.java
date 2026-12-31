package dev.oreslang.binding;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.binding.MetadataPlanV1.*;

/** Closed literal-only syntax staging. Not a full-source parser or lowering authority. */
public final class MetadataSyntaxV1 {
    private static final int MAX_INPUT = 4096;
    public record Literal(Type type, Object value) {}
    public record Field(Slot slot, Literal defaultValue) {}
    public record Supplied(Item item, Literal value) {}
    public record Context(List<Literal> slots) {
        public Context { slots = List.copyOf(slots); }
    }
    private final String source;
    private int pos;
    private MetadataSyntaxV1(String source) {
        if (source == null || source.length() > MAX_INPUT) throw bad();
        this.source = source;
    }
    private static IllegalArgumentException bad() { return new IllegalArgumentException("invalid or unsupported metadata fragment"); }
    private void ws() { while (pos < source.length() && " \t\r\n".indexOf(source.charAt(pos)) >= 0) pos++; }
    private boolean eat(String s) { ws(); if (!source.startsWith(s,pos)) return false; pos += s.length(); return true; }
    private void need(String s) { if (!eat(s)) throw bad(); }
    private static boolean alpha(char c) { return c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'; }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private String name() {
        ws(); int start=pos;
        if (pos==source.length() || !alpha(source.charAt(pos))) throw bad();
        pos++;
        while(pos<source.length() && (alpha(source.charAt(pos)) || digit(source.charAt(pos)))) pos++;
        if (pos-start>128) throw bad();
        return source.substring(start,pos);
    }
    private Type type() { return switch(name()) { case "int" -> Type.I64; case "bool" -> Type.BOOLEAN; case "string" -> Type.STRING; default -> throw bad(); }; }
    private Literal literal() {
        ws(); if (pos==source.length()) throw bad();
        if (source.charAt(pos)=='"') {
            int start=++pos;
            while(pos<source.length() && source.charAt(pos)!='"') {
                char c=source.charAt(pos++);
                if(c=='\\' || c<0x20 || c>0x7e) throw bad();
            }
            if(pos==source.length()) throw bad();
            String v=source.substring(start,pos++);return new Literal(Type.STRING,v);
        }
        if (alpha(source.charAt(pos))) return switch(name()) { case "true" -> new Literal(Type.BOOLEAN,true); case "false" -> new Literal(Type.BOOLEAN,false); default -> throw bad(); };
        int start=pos;
        if(source.charAt(pos)=='-') pos++;
        int first=pos;
        while(pos<source.length() && digit(source.charAt(pos))) pos++;
        if(first==pos) throw bad();
        try { return new Literal(Type.I64,Long.parseLong(source.substring(start,pos))); } catch(NumberFormatException e) { throw bad(); }
    }
    private void end() { ws(); if(pos!=source.length()) throw bad(); }
    public static List<Field> schema(String text) {
        var p=new MetadataSyntaxV1(text);p.need("@");if(!p.name().equals("bind"))throw bad();p.need("(");
        var fields=new ArrayList<Field>();
        do {
            if(fields.size()==CAP)throw bad();
            Type t=p.type();String n=p.name();Literal v=p.eat("?=")?p.literal():null;
            if(v!=null&&v.type()!=t)throw bad();
            fields.add(new Field(new Slot(n,t,v!=null),v));
        } while(p.eat(","));
        p.need(")");p.end();return List.copyOf(fields);
    }
    public static List<Supplied> binding(String text) {
        var p=new MetadataSyntaxV1(text);p.need("::");p.ws();
        if(p.pos<p.source.length()&&p.source.charAt(p.pos)!='('&&!p.name().equals("bind"))throw bad();
        p.need("(");var items=new ArrayList<Supplied>();
        if(!p.eat(")")) {
            do {
                if(items.size()==CAP)throw bad();String n=p.name();p.need("=");Literal v=p.literal();items.add(new Supplied(new Item(n,v.type()),v));
            } while(p.eat(","));p.need(")");
        }
        p.end();return List.copyOf(items);
    }
    /** Compose only fragments parsed here; ordinary names are collision checks, not arguments. */
    public static Context prepare(String schemaText,String bindingText,String[] ordinary) {
        var fields=schema(schemaText);var values=binding(bindingText);
        var plan=build(fields.stream().map(Field::slot).toArray(Slot[]::new),values.stream().map(Supplied::item).toArray(Item[]::new),ordinary);
        if(plan.status!=Status.OK)throw bad();
        Literal[] slots=new Literal[fields.size()];
        for(int i=0;i<values.size();i++)slots[plan.slotAt(i)]=values.get(i).value();
        for(int i=0;i<slots.length;i++)if((plan.defaults&(1<<i))!=0)slots[i]=fields.get(i).defaultValue();
        return new Context(List.of(slots));
    }
}
