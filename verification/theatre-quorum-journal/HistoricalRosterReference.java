// HOST ONLY: independent fixture wire verifier. Not Atto guest or actor migration.
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.util.*;

public final class HistoricalRosterReference {
  static final HexFormat HEX=HexFormat.of();
  static final byte[] TAG=b("atto-fixture-roster-v1\0"), ACK=b("atto-fixture-roster-ack-v1\0");
  static final byte[] SCOPE=h(b("fixture tenant/group/topic generation"));
  static final byte[] PKCS=HEX.parseHex("302e020100300506032b657004220420"), SPKI=HEX.parseHex("302a300506032b6570032100");
  static byte[] b(String s){return s.getBytes(StandardCharsets.UTF_8);}
  static byte[] h(byte[] x){try{return MessageDigest.getInstance("SHA-256").digest(x);}catch(GeneralSecurityException e){throw new AssertionError(e);}}
  static byte[] fill(int n,int x){byte[] r=new byte[n];Arrays.fill(r,(byte)x);return r;}
  static byte[] cat(byte[]... xs){var out=new ByteArrayOutputStream();for(byte[] x:xs)out.writeBytes(x);return out.toByteArray();}
  static byte[] u64(long x){return ByteBuffer.allocate(8).putLong(x).array();}
  static byte[] sign(int seed,byte[] msg)throws GeneralSecurityException{var f=KeyFactory.getInstance("Ed25519");var s=Signature.getInstance("Ed25519");s.initSign(f.generatePrivate(new PKCS8EncodedKeySpec(cat(PKCS,fill(32,seed)))));s.update(msg);return s.sign();}
  static boolean verify(byte[] pk,byte[] msg,byte[] sig)throws GeneralSecurityException{if(pk.length!=32||sig.length!=64)return false;var f=KeyFactory.getInstance("Ed25519");var s=Signature.getInstance("Ed25519");s.initVerify(f.generatePublic(new X509EncodedKeySpec(cat(SPKI,pk))));s.update(msg);try{return s.verify(sig);}catch(SignatureException e){return false;}}
  static final byte[][] PUB={HEX.parseHex("8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c"),HEX.parseHex("8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394"),HEX.parseHex("ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1"),HEX.parseHex("ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c")};
  static byte[] entry(int id,long epoch,int seed){return cat(fill(16,id),u64(epoch),PUB[seed-1]);}
  static byte[] manifest(long seq,byte[] body,byte[] a,byte[] z){return cat(TAG,SCOPE,u64(seq),h(body),new byte[]{2},a,z);}
  static byte[] at(byte[] m,int off,int n){return Arrays.copyOfRange(m,off,off+n);}
  static boolean eq(byte[] a,byte[] z){return Arrays.equals(a,z);}
  static final int START=TAG.length+73;
  static boolean valid(byte[] m,byte[] sig,byte[] body)throws GeneralSecurityException{
    if(m.length!=START+112||body.length>1024||!verify(PUB[0],m,sig))return false;
    if(!eq(at(m,0,TAG.length),TAG)||!eq(at(m,TAG.length,32),SCOPE)||!eq(at(m,TAG.length+40,32),h(body))||m[START-1]!=2)return false;
    long seq=ByteBuffer.wrap(m,TAG.length+32,8).getLong();if(seq!=1&&seq!=2)return false;
    for(int i=0;i<2;i++){int off=START+i*56;if(!eq(at(m,off,16),fill(16,i+1))||ByteBuffer.wrap(m,off+16,8).getLong()==0)return false;}
    return !eq(at(m,START+24,32),at(m,START+80,32));
  }
  static byte[] ackMessage(byte[] m,byte[] member){return cat(ACK,h(m),member);}
  static boolean ack(byte[] m,byte[] member,byte[] sig)throws GeneralSecurityException{
    if(member.length!=56||!(eq(member,at(m,START,56))||eq(member,at(m,START+56,56))))return false;
    return verify(at(member,24,32),ackMessage(m,member),sig);
  }
  static void need(boolean x){if(!x)throw new AssertionError("roster parity");}
  public static void main(String[] args)throws GeneralSecurityException{
    byte[] a=entry(1,1,2),z=entry(2,1,3),a2=entry(1,9007199254740993L,4),body=b("old event"),freshBody=b("new event");
    byte[] old=manifest(1,body,a,z),fresh=manifest(2,freshBody,a2,z),os=sign(1,old),fs=sign(1,fresh);
    need(HEX.formatHex(h(old)).equals("0b4230cc5769643424087bf3c04de39f0b0385b676ae4534188f9a293365f93d"));
    need(valid(old,os,body)&&valid(fresh,fs,freshBody));
    byte[] as=sign(2,ackMessage(old,a)),ns=sign(4,ackMessage(fresh,a2));
    need(ack(old,a,as)&&ack(fresh,a2,ns)&&!ack(old,a2,ns)&&!ack(old,a,ns)&&!ack(fresh,a,as));
    need(!valid(old,os,freshBody));
    for(byte[] bad:new byte[][]{manifest(1,body,z,a),manifest(1,body,a,a),manifest(1,body,entry(1,0,2),z),manifest(1,body,a,entry(2,1,2))})need(!valid(bad,sign(1,bad),body));
    for(int bit=0;bit<512;bit++){byte[] bad=os.clone();bad[bit/8]^=(byte)(1<<(bit%8));need(!valid(old,bad,body));bad=as.clone();bad[bit/8]^=(byte)(1<<(bit%8));need(!ack(old,a,bad));}
    System.out.println("JAVA_HISTORICAL_ROSTER_PASS golden=1 bitflips=1024 malformed_rosters=4 guest_atto=0");
  }
}
