package dev.atto.runtime.memory;

/** Owner-lane-only continuation backing. The confined FFM arena must never
 * migrate threads. STOP seals admission; explicit lease retirement drains.
 * Host scheduler must deliver STOP/resume/close on the original owner lane.
 */
public final class ContinuationBackingV1 implements AutoCloseable {
    private final Thread owner=Thread.currentThread();
    private MultiPoolScopedAllocationV1 scope;
    private boolean stopped,writer,quarantined;
    private int readers;
    private ContinuationBackingV1(){}
    public static ContinuationBackingV1 try_open(MultiPoolReservationLedgerV1 ledger,boolean[] selected,long[] amounts){
        var result=new ContinuationBackingV1();
        result.scope=MultiPoolScopedAllocationV1.try_open(ledger,selected,amounts);
        return result.scope==null?null:result;
    }
    private void check(){if(Thread.currentThread()!=owner)throw new IllegalStateException("foreign owner lane");}
    private void drain(){
        if(!stopped||writer||readers!=0||scope==null||quarantined)return;
        try{scope.close();scope=null;}
        catch(RuntimeException|Error e){quarantined=true;throw e;}
    }
    public boolean stop(){check();if(stopped)return false;stopped=true;drain();return true;}
    public boolean retired(){check();return scope==null;}
    public boolean quarantined(){check();return quarantined;}
    @Override public void close(){stop();}
    public ReadLease try_read(){
        check();if(stopped||writer||readers>=4096)return null;
        var l=new ReadLease();readers++;return l;
    }
    public ExecutionLease try_execute(){
        check();if(stopped||writer||readers!=0)return null;
        var l=new ExecutionLease();writer=true;return l;
    }
    public final class ReadLease implements AutoCloseable {
        private boolean active=true;
        private ReadLease(){}
        public byte read(int p,long i){check();if(!active)throw new IllegalStateException("closed lease");return scope.read(p,i);}
        @Override public void close(){check();if(!active)return;active=false;readers--;drain();}
    }
    public final class ExecutionLease implements AutoCloseable {
        private boolean active=true;
        private ExecutionLease(){}
        private void access(){check();if(!active)throw new IllegalStateException("closed lease");}
        public byte read(int p,long i){access();return scope.read(p,i);}
        public void write(int p,long i,byte value){access();scope.write(p,i,value);}
        @Override public void close(){check();if(!active)return;active=false;writer=false;drain();}
    }
}
