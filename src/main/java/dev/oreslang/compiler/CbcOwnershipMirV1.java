package dev.oreslang.compiler;

import java.util.*;

/** Bounded resource-slot CFG validator. Restricted affine-plan lowering uses it;
 * exceptional edges, loans, allocation identities and liveness are not proved. */
public final class CbcOwnershipMirV1 {
    private CbcOwnershipMirV1() {}
    static final int MAX_SYMBOLS=256, MAX_BLOCKS=4097, MAX_EDGES=32768, MAX_OPS=65536, MAX_ID=256;
    public enum Type { RESOURCE, I64, BOOL }
    public enum Op { ACQUIRE, USE, CONSUME }
    private static boolean validId(String id) { return id!=null&&!id.isBlank()&&id.length()<=MAX_ID; }
    public record Symbol(String name, Type type) {
        public Symbol { if(!validId(name)||type==null)throw bad("symbol"); }
    }
    public record Instruction(Op op, String symbol) {
        public Instruction { if(op==null||!validId(symbol))throw bad("operand"); }
    }
    public record Block(String id, List<Instruction> instructions, List<String> successors) {
        public Block {
            if(!validId(id)||instructions==null||successors==null||instructions.size()>MAX_OPS||successors.size()>MAX_BLOCKS)throw bad("block budget or identity");
            instructions=List.copyOf(instructions); successors=List.copyOf(successors);
            for(String s:successors)if(!validId(s))throw bad("successor identity");
        }
    }
    public static final class Verified {
        private final List<Symbol> symbols;
        private final List<Block> blocks;
        private final String entry;
        private Verified(List<Symbol> symbols, List<Block> blocks, String entry) {
            this.symbols=List.copyOf(symbols); this.blocks=List.copyOf(blocks); this.entry=entry;
        }
        public List<Symbol> symbols() { return symbols; }
        public List<Block> blocks() { return blocks; }
        public String entry() { return entry; }
    }
    public static Verified validate(List<Symbol> inputSymbols, List<Block> input, String entry) {
        if(inputSymbols==null||input==null||inputSymbols.size()>MAX_SYMBOLS||input.size()>MAX_BLOCKS||!validId(entry))throw bad("CFG budget or entry");
        List<Symbol> symbols=List.copyOf(inputSymbols);
        Map<String,Integer> indexes=new HashMap<>();
        for(int i=0;i<symbols.size();i++)if(indexes.putIfAbsent(symbols.get(i).name(),i)!=null)throw bad("duplicate symbol");
        List<Block> blocks=List.copyOf(input);
        Map<String,Block> byId=new HashMap<>();
        long edges=0,ops=0;
        for(Block b:blocks) {
            if(byId.putIfAbsent(b.id(),b)!=null)throw bad("duplicate block");
            edges+=b.successors().size();ops+=b.instructions().size();
            if(edges>MAX_EDGES||ops>MAX_OPS)throw bad("CFG work budget");
        }
        if(!byId.containsKey(entry))throw bad("missing entry");
        for(Block b:blocks) {
            if(new HashSet<>(b.successors()).size()!=b.successors().size())throw bad("duplicate successor");
            for(String successor:b.successors())if(!byId.containsKey(successor))throw bad("unknown successor");
        }
        Map<String,BitSet> incoming=new HashMap<>();
        Deque<String> todo=new ArrayDeque<>();incoming.put(entry,new BitSet(symbols.size()));todo.add(entry);
        while(!todo.isEmpty()) {
            Block b=byId.get(todo.removeFirst());BitSet live=(BitSet)incoming.get(b.id()).clone();
            for(Instruction i:b.instructions()) {
                Integer index=indexes.get(i.symbol());
                if(index==null||symbols.get(index).type()!=Type.RESOURCE)throw bad("unresolved or nonresource operand");
                switch(i.op()) {
                    case ACQUIRE -> { if(live.get(index))throw bad("duplicate acquire");live.set(index); }
                    case USE -> { if(!live.get(index))throw bad("use without ownership"); }
                    case CONSUME -> { if(!live.get(index))throw bad("double or invalid consume");live.clear(index); }
                }
            }
            if(b.successors().isEmpty()&&!live.isEmpty())throw bad("undischarged resource at exit");
            // This bitmap is never mutated again. Each processed successor clones it.
            for(String s:b.successors()) {
                BitSet old=incoming.putIfAbsent(s,live);
                if(old==null)todo.add(s);else if(!old.equals(live))throw bad("inconsistent ownership at join");
            }
        }
        if(incoming.size()!=blocks.size())throw bad("unreachable block");
        return new Verified(symbols,blocks,entry);
    }
    private static IllegalArgumentException bad(String msg){return new IllegalArgumentException(msg);}
}
