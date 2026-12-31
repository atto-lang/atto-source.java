import java.nio.charset.StandardCharsets;
import java.util.*;

/** Bounded host-side format validator; never authorizes effects. */
public final class OntologyFiniteIrV1 {
    public enum Status { COMPLETE, INVALID, INDETERMINATE }
    private static boolean id(String s) { return s.matches("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,63}"); }
    private static boolean var(String s) { return s.matches("\\?[A-Za-z_][A-Za-z0-9_]{0,62}"); }
    private static boolean atom(String[] a, Map<String,String> constants,
            Map<String,List<String>> relations, Map<String,String> vars, boolean head, boolean ground) {
        List<String> sig = relations.get(a[0]);
        if (sig == null || a.length != sig.size()+1) return false;
        for (int i=1;i<a.length;i++) {
            String t=a[i], ty=sig.get(i-1);
            if (!ground && var(t)) {
                String old=vars.get(t);
                if (old==null) { if(head) return false; vars.put(t,ty); }
                else if (!old.equals(ty)) return false;
            } else if (!ty.equals(constants.get(t))) return false;
        }
        return true;
    }
    public static Status validate(byte[] bytes) {
        if (bytes==null) return Status.INVALID;
        if (bytes.length>65536) return Status.INDETERMINATE;
        for(byte x:bytes) if(x!=10 && (x<33 || x>126)) return Status.INVALID;
        if(bytes.length==0 || bytes[bytes.length-1]!=10) return Status.INVALID;
        String[] lines=new String(bytes,StandardCharsets.US_ASCII).split("\n",-1);
        if(!lines[0].equals("ATTO-ONTOLOGY-FINITE/1")) return Status.INVALID;
        if(lines.length-2>512) return Status.INDETERMINATE;
        Map<String,String> constants=new HashMap<>();
        Map<String,List<String>> relations=new HashMap<>();
        Set<String> rules=new HashSet<>();
        int section=-1; String previous="";
        for(int i=1;i<lines.length-1;i++) {
            String line=lines[i];
            if(line.length()>1024) return Status.INDETERMINATE;
            String[] f=line.split("\\|",-1);
            int s=List.of("C","R","F","Q").indexOf(f[0]);
            if(s<0 || s<section || (s==section && line.compareTo(previous)<=0)) return Status.INVALID;
            section=s; previous=line;
            for(String x:f) if(x.isEmpty()) return Status.INVALID;
            if(s==0) {
                if(f.length!=3 || !id(f[1]) || !id(f[2]) || constants.putIfAbsent(f[1],f[2])!=null) return Status.INVALID;
            } else if(s==1) {
                if(f.length>10) return Status.INDETERMINATE;
                if(f.length<2) return Status.INVALID;
                for(int j=1;j<f.length;j++) if(!id(f[j])) return Status.INVALID;
                if(relations.putIfAbsent(f[1],List.of(Arrays.copyOfRange(f,2,f.length)))!=null) return Status.INVALID;
            } else if(s==2) {
                if(f.length<2 || !atom(Arrays.copyOfRange(f,1,f.length),constants,relations,new HashMap<>(),false,true)) return Status.INVALID;
            } else {
                if(f.length>11) return Status.INDETERMINATE;
                if(f.length<3 || !id(f[1]) || !rules.add(f[1])) return Status.INVALID;
                Map<String,String> vars=new HashMap<>();
                for(int j=3;j<f.length;j++) if(!atom(f[j].split(",",-1),constants,relations,vars,false,false)) return Status.INVALID;
                if(!atom(f[2].split(",",-1),constants,relations,vars,true,false)) return Status.INVALID;
            }
        }
        return Status.COMPLETE;
    }
    // Reads at most one byte beyond the bound, even on a hostile stream.
    public static void main(String[] args) throws Exception {
        System.out.println(validate(System.in.readNBytes(65537)).name());
    }
}
