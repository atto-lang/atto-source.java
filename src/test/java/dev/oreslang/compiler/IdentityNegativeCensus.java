package dev.oreslang.compiler;
import java.util.*;
public final class IdentityNegativeCensus {
 private static byte[] encode(String pkg,String scope,List<String> enclosing,String kind,String name,List<String> overload){
  return new IncrementalDeclarationId(pkg,"namespace",scope,enclosing,kind,name,overload).canonical();
 }
 private static byte[] standard(List<String> enclosing,List<String> overload){return encode("workspace:shop","net.http",enclosing,"function","send",overload);}
 private static void reject(Runnable action){try{action.run();}catch(IllegalArgumentException expected){return;}throw new AssertionError("accepted invalid identity");}
 public static void main(String[] args){
  int rejected=0;
  for(int i=0;i<=32;i++){
   String s="a"+(char)(i==32?127:i)+"b";
   reject(()->encode(s,"net.http",List.of(),"function","send",List.of()));
   reject(()->encode("workspace:shop",s,List.of(),"function","send",List.of()));
   reject(()->encode("workspace:shop","net.http",List.of(s),"function","send",List.of()));
   reject(()->encode("workspace:shop","net.http",List.of(),s,"send",List.of()));
   reject(()->encode("workspace:shop","net.http",List.of(),"function",s,List.of()));
   reject(()->encode("workspace:shop","net.http",List.of(),"function","send",List.of(s)));
   rejected+=6;
  }
  if(rejected!=198)throw new AssertionError("census");
  String good="é".repeat(256),bad="é".repeat(257);
  encode(good,"net.http",List.of(),"function","send",List.of());
  encode("workspace:shop","net.http",List.of(),"function",good,List.of());
  reject(()->encode(bad,"net.http",List.of(),"function","send",List.of()));
  reject(()->encode("workspace:shop","net.http",List.of(),"function",bad,List.of()));
  standard(Collections.nCopies(128,"x"),List.of());standard(List.of(),Collections.nCopies(128,"x"));
  reject(()->standard(Collections.nCopies(129,"x"),List.of()));reject(()->standard(List.of(),Collections.nCopies(129,"x")));
  standard(List.of("é".repeat(2048)),List.of());standard(List.of(),List.of("é".repeat(2048)));
  reject(()->standard(List.of("é".repeat(2049)),List.of()));reject(()->standard(List.of(),List.of("é".repeat(2049))));
  var tail=new ArrayList<>(Collections.nCopies(15,"x".repeat(4096)));tail.add("x");
  int n=65536-standard(List.of(),tail).length+1;
  if(n<1||n>=4096)throw new AssertionError("fixture");
  tail.set(15,"x".repeat(n));if(standard(List.of(),tail).length!=65536)throw new AssertionError("bound");
  tail.set(15,"x".repeat(n+1));reject(()->standard(List.of(),tail));
  System.out.println("IDENTITY_NEGATIVE_CENSUS controls=198 boundaries=14 PASS");
 }
}
