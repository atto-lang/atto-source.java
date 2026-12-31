package dev.oreslang.binding;

import static dev.oreslang.binding.MetadataSyntaxV1.*;

public final class MetadataSyntaxV1Test {
    private static void check(boolean b) { if(!b)throw new AssertionError(); }
    private static void reject(Runnable r) { try { r.run(); } catch(IllegalArgumentException expected) { return; } throw new AssertionError("accepted invalid fragment"); }
    public static void main(String[] args) {
        String s="@bind(int count ?= 9, bool active ?= true, string label ?= \"base\")";
        String[] ordinary={"args"}; int positives=0, negatives=0;
        String[] names={"count","active","label"}, vals={"42","false","\"explicit\""};
        Object[] defaults={9L,true,"base"}, explicit={42L,false,"explicit"};
        int[][] permutations={{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
        for(int mask=0;mask<8;mask++)for(int[] order:permutations)for(String prefix:new String[]{"::(","::bind("}) {
            var b=new StringBuilder(prefix);boolean first=true;
            for(int i:order)if((mask&(1<<i))!=0){if(!first)b.append(',');first=false;b.append(names[i]).append('=').append(vals[i]);}
            var c=prepare(s,b.append(')').toString(),ordinary);
            for(int i=0;i<3;i++)check(c.slots().get(i).value().equals((mask&(1<<i))==0?defaults[i]:explicit[i]));
            positives++;
        }
        for(String b:new String[]{"::(count=1,count=2)","::(args=1)","::(self=1)","::(count=true)","::(count=9223372036854775808)","::(count=-9223372036854775809)","::(count=1+2)","::(count:1)","::(count=1,)","::(count=1)(2)","::binding(count=1)","::(label=\"unterminated)","::(label=\"a\\n\")","::(active=trueish)","::(count==1)","::(count=1) trailing","::(count=1/*x*/)","::(count=1\u0000)"}){reject(()->prepare(s,b,ordinary));negatives++;}
        for(String a:new String[]{"@bind()","@bind(int args ?= 0)","@bind(int self ?= 0)","@bind(int x ?= false)","@bind(int x, int x)","@bind(int x ?= 1,)","@bind(int x)","@binding(int x ?= 1)","@bind(int x ?= 1) fnc","@bind(int x ?= 1+2)","@bind(int x ? = 1)"}){reject(()->prepare(a,"::()",ordinary));negatives++;}
        check(prepare("@bind(int count)","::(count=-9223372036854775808)",ordinary).slots().getFirst().value().equals(Long.MIN_VALUE));positives++;
        check(prepare("@bind(int count)","::(count=9223372036854775807)",ordinary).slots().getFirst().value().equals(Long.MAX_VALUE));positives++;
        check(ordinary[0].equals("args"));
        System.out.println("METADATA_SYNTAX_HOST_ONLY positive="+positives+" negative="+negatives);
    }
}
