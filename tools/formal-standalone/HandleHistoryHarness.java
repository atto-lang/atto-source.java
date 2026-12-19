package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;

final class HandleHistoryHarness {
    private static final ActorSlabHeap.Status OK=ActorSlabHeap.Status.OK;
    private static final ActorSlabHeap.Status RETIRED=ActorSlabHeap.Status.RETIRED;
    private static final ActorSlabHeap.Status STALE=ActorSlabHeap.Status.STALE_HANDLE;
    private static final ActorSlabHeap.Status FULL=ActorSlabHeap.Status.HANDLE_TABLE_FULL;
    private static long checks;
    private static void check(boolean yes,String what){if(!yes)throw new AssertionError(what);}
    private static long[] snapshot(ActorSlabHeap h){
        return new long[]{h.liveObjects(),h.liveBlockBytes(),h.livePages(),h.freePages(),
                h.committedBytes(),h.metadataBytes(),h.quarantinedHandles()};
    }
    // Independent oracle stores issuance count and active words, not allocator table entries.
    private static void history(int[] ops,boolean exhaust) {
        var heap=new ActorSlabHeap(16384,16384,4096,2,2);
        try{
            check(heap.handleSlotBits()==2 && heap.handleMaxGeneration()==3,"profile");
            var queue=new ArrayDeque<Integer>();queue.add(1);queue.add(2);
            var active=new ArrayList<Integer>();
            int[] issued={0,0,0};boolean retired=false;
            for(int op:ops){
                long[] before=snapshot(heap);
                if(op==0){
                    var r=heap.allocateHandle(16,8);
                    if(retired||queue.isEmpty()){
                        check(r.status()==(retired?RETIRED:FULL),"allocation denial");
                        check(Arrays.equals(before,snapshot(heap)),"failed allocation accounting");
                    }else{
                        int slot=queue.remove();int expected=4*(++issued[slot])+slot;
                        check(r.ok()&&r.word()==expected,"FIFO allocation");
                        active.add(expected);
                    }
                }else if(op==1||op==2){
                    if(active.isEmpty()) {
                        check(heap.freeHandle(0)==(retired?RETIRED:ActorSlabHeap.Status.INVALID_REF),"empty free");
                        check(Arrays.equals(before,snapshot(heap)),"empty free accounting");
                    }else{
                        int i=op==1?0:active.size()-1;int word=active.get(i);
                        if(retired){
                            check(heap.freeHandle(word)==RETIRED,"retired free");
                            check(Arrays.equals(before,snapshot(heap)),"retired free accounting");
                        }else{
                            check(heap.freeHandle(word)==OK,"release");
                            active.remove(i);int slot=word%4;
                            if(issued[slot]<3)queue.add(slot);
                        }
                    }
                }else if(op==3){
                    check(heap.freeHandle(0)==(retired?RETIRED:ActorSlabHeap.Status.INVALID_REF),"null free");
                    check(Arrays.equals(before,snapshot(heap)),"null free accounting");
                }else if(op==4){
                    var expected=retired?RETIRED:queue.isEmpty()?FULL:ActorSlabHeap.Status.INVALID_SIZE;
                    check(heap.allocateHandle(0,8).status()==expected,"invalid size");
                    check(Arrays.equals(before,snapshot(heap)),"invalid size accounting");
                }else if(op==5){
                    heap.close();retired=true;
                }else throw new AssertionError("unknown operation");
                int first=0;
                for(int gen=1;gen<=3;gen++)for(int slot=1;slot<=2;slot++){
                    int word=gen*4+slot;var r=heap.resolveHandle(word);
                    boolean live=!retired&&active.contains(word);
                    check(r.status()==(retired?RETIRED:live?OK:STALE),"resolve "+word);
                    if(live){check(r.word()!=0 && r.word()!=first,"distinct live allocations");first=r.word();}
                    checks++;
                }
                check(heap.liveObjects()==(retired?0:active.size()),"live object accounting");
            }
            if(exhaust)check(heap.quarantinedHandles()==2&&heap.liveObjects()==0,"permanent quarantine");
        } finally { heap.close(); }
    }
    public static void main(String[] args){
        for(int n=0;n<7776;n++){
            int v=n;int[] ops=new int[5];
            for(int i=0;i<ops.length;i++){ops[i]=v%6;v/=6;}
            history(ops,false);
        }
        history(new int[]{0,1,0,1,0,1,0,1,0,1,0,1,0},true);
        check(checks==233358,"inventory");
        System.out.println("HANDLE_HISTORY_PASS histories=7776 directed=1 comparisons="+checks);
    }
}
