package dev.oreslang.binding;
import static dev.oreslang.binding.MetadataPlanV1.*;
final class MetadataSchemaV1Test {
    private static int checks;
    private static void check(String name,Status expected){
        Plan p=build(new Slot[]{new Slot(name,Type.I64,true)},new Item[0],new String[0]);
        if(p.status!=expected||p.supplied!=0||p.defaults!=(expected==Status.OK?1:0))throw new AssertionError();
        checks++;
    }
    public static void main(String[] args){
        checks=0;
        for(int c=0;c<256;c++){
            boolean alpha=(c>=65&&c<=90)||(c>=97&&c<=122)||c==95, digit=c>=48&&c<=57;
            check(String.valueOf((char)c),alpha?Status.OK:Status.SCHEMA);
            check("x"+(char)c,alpha||digit?Status.OK:Status.SCHEMA);
        }
        for(int n:new int[]{127,128,129})check("a".repeat(n),n<=128?Status.OK:Status.SCHEMA);
        for(String n:new String[]{"","self","this"})check(n,Status.SCHEMA);
        for(String n:new String[]{"Self","This","self_","this1"})check(n,Status.OK);
        if(checks!=522)throw new AssertionError();
        System.out.println("METADATA_SCHEMA_HOST_ONLY "+checks);
    }
}
