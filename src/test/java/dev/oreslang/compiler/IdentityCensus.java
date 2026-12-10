package dev.oreslang.compiler;
import java.util.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
public final class IdentityCensus {
 public static void main(String[] args) throws Exception {
  var seen=new HashSet<String>();
  var paths=List.of(List.<String>of(),List.of("a"),List.of("a","bc"),List.of("ab","c"));
  var overloads=List.of(List.<String>of(),List.of("int"),List.of("x","yz"),List.of("xy","z"));
  var hash=MessageDigest.getInstance("SHA-256");
  for(var pkg:List.of("workspace:shop","p_"+"a".repeat(64),"p_"+"b".repeat(64)))
  for(var scope:List.of(List.of("namespace","a"),List.of("namespace","a.b"),List.of("file","a.atto"),List.of("file","a/b.atto")))
  for(var enclosing:paths)
  for(var kind:List.of("function","method","constructor","type","field","actor","constant"))
  for(var name:List.of("f","ab","a:b","é","e\u0301"))
  for(var overload:overloads){
   byte[] b=new IncrementalDeclarationId(pkg,scope.get(0),scope.get(1),enclosing,kind,name,overload).canonical();
   String hex=HexFormat.of().formatHex(b);
   if(!seen.add(hex))throw new AssertionError("collision");
   hash.update(ByteBuffer.allocate(4).putInt(b.length).array());hash.update(b);
  }
  if(seen.size()!=6720)throw new AssertionError("count");
  String digest=HexFormat.of().formatHex(hash.digest());
  if(!digest.equals("1ef719c495e56107c7d0179c7b9cb530d566a7feca1d4ac1850cb227addf19ff"))throw new AssertionError("digest mismatch");
  System.out.println("vectors="+seen.size()+" sha256="+digest);
 }
}
