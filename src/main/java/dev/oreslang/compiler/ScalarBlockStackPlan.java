package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/**
 * Experimental storage plan for verified synchronous i64 block MIR.
 * Slots are logical 8-byte payload cells, not physical native stack size.
 * Each block starts with distinct parameter cells. Edges require parallel
 * copies (or disjoint staging) before target parameters become live.
 */
final class ScalarBlockStackPlan {
    private ScalarBlockStackPlan() {}
    record BlockPlan(List<Integer> valueSlots, int cells) {
        BlockPlan { valueSlots = List.copyOf(valueSlots); }
    }
    record Plan(List<BlockPlan> blocks, int payloadCells, int edgeScratchCells) {
        Plan { blocks = List.copyOf(blocks); }
        int payloadBytes() { return Math.multiplyExact(payloadCells, Long.BYTES); }
        int scratchBytes() { return Math.multiplyExact(edgeScratchCells, Long.BYTES); }
        int totalCellBytes() { return Math.addExact(payloadBytes(), scratchBytes()); }
    }
    private static void use(Value value,int position,int[] last) {
        if(value instanceof Ref r) last[r.index()] = Math.max(last[r.index()],position);
    }
    private static void edge(Edge edge,int position,int[] last) {
        for(Value v:edge.arguments()) use(v,position,last);
    }
    static Plan plan(List<Block> input,int entryArity) {
        List<Block> blocks=List.copyOf(input);
        verify(blocks,entryArity);
        var plans=new ArrayList<BlockPlan>();
        int peak=0,scratch=0;
        for(Block b:blocks) {
            int n=b.arity()+b.instructions().size(), end=b.instructions().size();
            int[] last=new int[n], slots=new int[n], owner=new int[n];
            Arrays.fill(last,-1); Arrays.fill(owner,-1);
            for(int i=0;i<end;i++) {
                var a=b.instructions().get(i);
                use(a.left(),i,last); use(a.right(),i,last);
            }
            switch(b.terminal()) {
                case Return r -> use(r.value(),end,last);
                case Jump j -> { edge(j.edge(),end,last); scratch=Math.max(scratch,j.edge().arguments().size()); }
                case Branch br -> {
                    use(br.left(),end,last); use(br.right(),end,last);
                    edge(br.yes(),end,last); edge(br.no(),end,last);
                    scratch=Math.max(scratch,Math.max(br.yes().arguments().size(),br.no().arguments().size()));
                }
            }
            int cells=b.arity();
            for(int i=0;i<b.arity();i++) { slots[i]=i; owner[i]=i; }
            for(int i=0;i<end;i++) {
                // Both operands are read before writing the result. Even an
                // unused checked arithmetic result gets a cell: it may trap.
                int slot=0;
                while(slot<cells && owner[slot]>=0 && last[owner[slot]]>i) slot++;
                if(slot==cells) cells++;
                int value=b.arity()+i; slots[value]=slot; owner[slot]=value;
            }
            var mapped=new ArrayList<Integer>(n);
            for(int slot:slots)mapped.add(slot);
            plans.add(new BlockPlan(mapped,cells));
            peak=Math.max(peak,cells);
        }
        return new Plan(plans,peak,scratch);
    }
}
