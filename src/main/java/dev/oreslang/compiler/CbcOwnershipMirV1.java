package dev.oreslang.compiler;

import java.util.*;

/** Restricted resource-slot CFG validator; not yet wired to production lowering. */
public final class CbcOwnershipMirV1 {
    private CbcOwnershipMirV1() {}
    public enum Type { RESOURCE, I64, BOOL }
    public enum Op { ACQUIRE, USE, CONSUME }
    public record Symbol(String name, Type type) {
        public Symbol { if (name == null || name.isBlank() || type == null) throw new IllegalArgumentException("symbol"); }
    }
    public record Instruction(Op op, String symbol) {
        public Instruction { Objects.requireNonNull(op); Objects.requireNonNull(symbol); }
    }
    public record Block(String id, List<Instruction> instructions, List<String> successors) {
        public Block { Objects.requireNonNull(id); instructions=List.copyOf(instructions); successors=List.copyOf(successors); }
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
        List<Symbol> symbols=List.copyOf(inputSymbols);
        Map<String,Type> types=new HashMap<>();
        for(Symbol s:symbols) if(types.putIfAbsent(s.name(),s.type())!=null) throw bad("duplicate symbol");
        List<Block> blocks=List.copyOf(input);
        Map<String,Block> byId=new HashMap<>();
        for(Block b:blocks) if(b.id().isBlank()||byId.putIfAbsent(b.id(),b)!=null) throw bad("duplicate or empty block");
        if(entry==null||!byId.containsKey(entry)) throw bad("missing entry");
        for(Block b:blocks) {
            if(new HashSet<>(b.successors()).size()!=b.successors().size())throw bad("duplicate successor");
            for(String successor:b.successors()) if(!byId.containsKey(successor)) throw bad("unknown successor");
        }
        Map<String,Set<String>> incoming=new HashMap<>();
        Deque<String> todo=new ArrayDeque<>(); incoming.put(entry,Set.of()); todo.add(entry);
        while(!todo.isEmpty()) {
            Block b=byId.get(todo.removeFirst()); Set<String> live=new HashSet<>(incoming.get(b.id()));
            for(Instruction i:b.instructions()) {
                if(types.get(i.symbol())!=Type.RESOURCE) throw bad("unresolved or nonresource operand");
                switch(i.op()) {
                    case ACQUIRE -> { if(!live.add(i.symbol())) throw bad("duplicate acquire"); }
                    case USE -> { if(!live.contains(i.symbol())) throw bad("use without ownership"); }
                    case CONSUME -> { if(!live.remove(i.symbol())) throw bad("double or invalid consume"); }
                }
            }
            if(b.successors().isEmpty()&&!live.isEmpty()) throw bad("undischarged resource at exit");
            Set<String> after=Set.copyOf(live);
            for(String s:b.successors()) {
                Set<String> old=incoming.putIfAbsent(s,after);
                if(old==null)todo.add(s); else if(!old.equals(after))throw bad("inconsistent ownership at join");
            }
        }
        if(incoming.size()!=blocks.size())throw bad("unreachable block");
        return new Verified(symbols,blocks,entry);
    }
    private static IllegalArgumentException bad(String msg){return new IllegalArgumentException(msg);}
}
