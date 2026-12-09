package dev.oreslang.compiler;

/** Immutable logical owner ledger for closed affine plans. No allocation or native ABI claim. */
public final class CbcTransferLedgerV1 {
    private CbcTransferLedgerV1() {}
    public static final int MAX_SLOTS=256;
    // Index = initial root identity. Value = current slot, dropped, returned or absent.
    public static final int DROPPED=-1, RETURNED=-2;
    public static final class State {
        private final int[] location;
        private State(int[] location){this.location=location;}
        public int location(int root){slot(root);return location[root];}
        public int rootAt(int s){slot(s);for(int r=1;r<=MAX_SLOTS;r++)if(location[r]==s)return r;return 0;}
        private boolean hasReturn(){for(int r:location)if(r==RETURNED)return true;return false;}
        public State move(int from,int to){
            int root=rootAt(from);
            if(root==0||rootAt(to)!=0||hasReturn())throw bad("invalid move");
            return changed(root,to);
        }
        public State drop(int from){int root=rootAt(from);if(root==0)throw bad("dead drop");return changed(root,DROPPED);}
        public State publish(int from){int root=rootAt(from);if(root==0||hasReturn())throw bad("invalid publication");return changed(root,RETURNED);}
        private State changed(int root,int value){int[] copy=location.clone();copy[root]=value;return new State(copy);}
        public void finish(boolean returnsOwner){
            for(int r:location)if(r>0)throw bad("live root at finish");
            if(hasReturn()!=returnsOwner)throw bad("return obligation");
        }
    }
    public static State initial(int... roots){
        if(roots==null||roots.length>MAX_SLOTS)throw bad("root budget");
        int[] location=new int[MAX_SLOTS+1];
        for(int root:roots){slot(root);if(location[root]!=0)throw bad("duplicate root");location[root]=root;}
        return new State(location);
    }
    private static void slot(int s){if(s<1||s>MAX_SLOTS)throw bad("slot domain");}
    private static IllegalArgumentException bad(String m){return new IllegalArgumentException("E_CBC_TRANSFER: "+m);}
}
