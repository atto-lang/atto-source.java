package dev.oreslang.compiler;

import java.util.List;
import static dev.oreslang.compiler.NestedReborrowLedgerV2.*;

/** Independent scalar reference of root/child identities and freeze rules. */
final class NestedReborrowLedgerV2Harness {
    private static final List<Descriptor> DESCRIPTORS=List.of(
            new Descriptor(0,Kind.EXCLUSIVE,-1),new Descriptor(0,Kind.SHARED,0));
    private static final int ACTIONS=14,LENGTH=5;
    private static long accepted,denied;
    private static void require(boolean ok) { if(!ok)throw new AssertionError("nested reborrow mismatch"); }
    private static final class Ref {
        boolean live,root,child;
        long oe,re,ce,firstRoot,firstChild;
        boolean step(int op) {
            switch(op) {
                case 0 -> { if(live||oe==2)return false;live=true;oe++; }
                case 1 -> { if(!live||root||child)return false;live=false; }
                case 2 -> { if(!live||root||re==2)return false;root=true;re++;if(firstRoot==0)firstRoot=re; }
                case 3 -> { if(!root||child||ce==2)return false;child=true;ce++;if(firstChild==0)firstChild=ce; }
                case 4 -> { if(!root||child)return false;root=false; }
                case 5 -> { if(!child)return false;child=false; }
                case 6 -> { return root&&!child; }
                case 7 -> { return child; }
                case 8 -> { return root&&!child&&re==firstRoot; }
                case 9 -> { return child&&ce==firstChild; }
                case 10 -> { if(!root||re!=firstRoot||child||ce==2)return false;child=true;ce++;if(firstChild==0)firstChild=ce; }
                case 11 -> { return !root&&!child; }
                case 12 -> { return live&&!root; }
                case 13 -> { return !live&&!root&&!child; }
                default -> throw new AssertionError();
            }
            return true;
        }
        Snapshot snapshot(){return new Snapshot(List.of(oe),List.of(re,ce),live?1:0,(root?1:0)|(child?2:0));}
    }
    private static void history(int code) {
        var a=new NestedReborrowLedgerV2(1,DESCRIPTORS,2);
        var ref=new Ref();
        OwnerToken o=null;LoanToken root=null,child=null,firstRoot=null,firstChild=null;
        for(int i=0;i<LENGTH;i++){
            int op=code%ACTIONS;code/=ACTIONS;
            Snapshot before=a.snapshot();
            boolean expected=ref.step(op),got=true;
            try{
                switch(op){
                    case 0 -> o=a.create(0);
                    case 1 -> a.retire(o);
                    case 2 -> {root=a.borrow(o,0);if(firstRoot==null)firstRoot=root;}
                    case 3 -> {child=a.reborrow(root,1);if(firstChild==null)firstChild=child;}
                    case 4 -> a.release(root);
                    case 5 -> a.release(child);
                    case 6 -> a.readLoan(root);
                    case 7 -> a.readLoan(child);
                    case 8 -> a.readLoan(firstRoot);
                    case 9 -> a.readLoan(firstChild);
                    case 10 -> {child=a.reborrow(firstRoot,1);if(firstChild==null)firstChild=child;}
                    case 11 -> a.suspend();
                    case 12 -> a.readOwner(o);
                    case 13 -> a.finish();
                    default -> throw new AssertionError();
                }
            }catch(IllegalArgumentException e){require(e.getMessage().startsWith("E_NESTED_REBORROW_V2:"));got=false;}
            require(got==expected);
            require(a.snapshot().equals(ref.snapshot()));
            if(got)accepted++;else{denied++;require(before.equals(a.snapshot()));}
        }
    }
    private static int controls;
    private static void reject(NestedReborrowLedgerV2 a,Runnable op){
        var before=a.snapshot();
        try{op.run();throw new AssertionError("expected rejection");}
        catch(IllegalArgumentException e){require(e.getMessage().startsWith("E_NESTED_REBORROW_V2:"));}
        require(before.equals(a.snapshot()));controls++;
    }
    private static void invalid(Runnable op){
        try{op.run();throw new AssertionError("expected descriptor rejection");}
        catch(IllegalArgumentException e){require(e.getMessage().startsWith("E_NESTED_REBORROW_V2:"));}
        controls++;
    }
    public static void main(String[] args){
        int histories=1;for(int i=0;i<LENGTH;i++)histories*=ACTIONS;
        for(int h=0;h<histories;h++)history(h);
        var descriptors=List.of(
                new Descriptor(0,Kind.EXCLUSIVE,-1),new Descriptor(0,Kind.SHARED,0),
                new Descriptor(0,Kind.SHARED,0),new Descriptor(0,Kind.EXCLUSIVE,0),
                new Descriptor(0,Kind.SHARED,3),new Descriptor(0,Kind.SHARED,-1),
                new Descriptor(1,Kind.EXCLUSIVE,-1),new Descriptor(0,Kind.SHARED,5));
        var a=new NestedReborrowLedgerV2(2,descriptors,2);
        var foreign=new NestedReborrowLedgerV2(2,descriptors,2);
        var o=a.create(0);var f=foreign.create(0);var fr=foreign.borrow(f,0);
        var r=a.borrow(o,0);var b=a.reborrow(r,1);var c=a.reborrow(r,2);
        require(b.parent()==r&&c.parent()==r&&b.owner()==o);
        reject(a,()->a.readLoan(r));reject(a,()->a.release(r));
        reject(a,()->a.reborrow(r,3));reject(a,()->a.borrow(o,5));
        reject(a,()->a.borrow(o,1));reject(a,()->a.reborrow(b,4));
        reject(a,()->a.reborrow(fr,1));reject(a,()->a.readOwner(o));
        reject(a,()->a.retire(o));reject(a,a::suspend);
        a.readLoan(b);a.readLoan(c);a.release(b);a.release(c);
        a.readLoan(r);var x=a.reborrow(r,3);var g=a.reborrow(x,4);
        reject(a,()->a.readLoan(x));reject(a,()->a.release(x));reject(a,()->a.release(r));
        reject(a,()->a.reborrow(r,1));
        var o1=a.create(1);var independent=a.borrow(o1,6);a.readLoan(independent);
        a.release(independent);a.retire(o1);
        a.readLoan(g);a.release(g);a.release(x);a.release(r);
        var r2=a.borrow(o,0);
        require(r2.generation()==2);
        reject(a,()->a.reborrow(r,1));reject(a,()->a.readLoan(r));reject(a,()->a.release(b));
        var b2=a.reborrow(r2,1);require(b2.generation()==2&&b2.parent()==r2);
        reject(a,()->a.readLoan(b));a.release(b2);
        reject(a,()->a.reborrow(r2,1));a.release(r2);
        reject(a,()->a.borrow(o,0));
        var shared=a.borrow(o,5);var leaf=a.reborrow(shared,7);
        a.readOwner(o);reject(a,()->a.readLoan(shared));reject(a,()->a.release(shared));
        a.release(leaf);a.readLoan(shared);a.release(shared);a.retire(o);
        var o2=a.create(0);reject(a,()->a.borrow(o,5));a.retire(o2);
        reject(a,()->a.create(0));a.finish();
        invalid(()->new NestedReborrowLedgerV2(1,List.of(new Descriptor(0,Kind.SHARED,0))));
        invalid(()->new NestedReborrowLedgerV2(1,List.of(new Descriptor(0,Kind.SHARED,-1),
                new Descriptor(0,Kind.EXCLUSIVE,0))));
        invalid(()->new NestedReborrowLedgerV2(2,List.of(new Descriptor(0,Kind.EXCLUSIVE,-1),
                new Descriptor(1,Kind.SHARED,0))));
        require(histories==537824&&accepted+denied==(long)histories*LENGTH&&controls==27);
        System.out.printf("NESTED_REBORROW_V2_PASS histories=%d steps=%d accepted=%d denied=%d directed=%d%n",
                histories,accepted+denied,accepted,denied,controls);
    }
}
