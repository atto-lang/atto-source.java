package dev.oreslang.runtime;
import java.util.Arrays;
final class ActorFrameArenaHostCheck {
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void reject(Class<? extends Throwable> type,Runnable r){try{r.run();}catch(Throwable e){if(type.isInstance(e))return;throw new AssertionError(e);}throw new AssertionError("accepted invalid action");}
    private static void sourceAdmission(ExecutionContext origin, int maxFrames, int bytes) {
        var ledger = new ActorChargeLedger(128);
        var arena = new ActorFrameArena(origin.allocationDomain(), maxFrames, bytes,
                ledger, n -> {}, n -> {}, 1);
        long scheduler = ExecutionContext.allocateRuntimeDomain();
        var parent = arena.newActorTaskExecution(scheduler);
        var root = arena.admitSourceRoot(parent, 64);
        arena.write(parent, root, 1, new byte[]{42});
        arena.suspend(parent, root);
        var child = arena.newActorTaskExecution(scheduler, parent);
        reject(LogicalStackOverflowException.class, () -> arena.admitSourceRoot(child, 64));
        check(!arena.isPoisoned() && arena.liveFrames()==1 && arena.usedBytes()==64);
        check(ledger.used(ActorChargeLedger.Kind.FRAME)==64 && arena.pendingBytes()==0);
        arena.resume(parent, root);
        check(arena.read(parent, root, 1, 1)[0]==42);
        arena.cancel(parent);
        // Freed capacity cannot resurrect the rejected admission.
        reject(SecurityException.class, () -> arena.admitSourceRoot(child, 64));
        reject(SecurityException.class, () -> arena.newActorTaskExecution(scheduler, child));
        arena.cancel(child);
        check(arena.usedBytes()==0 && arena.liveFrames()==0 && ledger.remaining()==128);
        var fresh = arena.newActorTaskExecution(scheduler);
        var ref = arena.admitSourceRoot(fresh, 64);
        check(arena.read(fresh, ref, 1, 1)[0]==0);
        arena.cancel(fresh);
        arena.retireQuiesced();
        check(ledger.remaining()==128 && arena.isRetired());
    }
    public static void main(String[] args){
        var origin=ExecutionContext.actor(20,1,30,7,1,0,0);
        sourceAdmission(origin, 1, 128);
        sourceAdmission(origin, 2, 64);
        var a=new ActorFrameArena(origin.allocationDomain(),4,64);
        int stale=0,forged=0;
        // Structural reference audit, not a nondeterministic GC timing test.
        var fields=ActorFrameArena.FrameRef.class.getDeclaredFields();
        check(fields.length==2);
        for(var field:fields){
            check(field.getType()==Object.class||field.getType()==ExecutionContext.class);
        }
        var other=new ActorFrameArena(origin.allocationDomain(),4,64);
        var first=a.newSynchronousExecution();var second=other.newSynchronousExecution();
        check(!first.id().equals(second.id()));
        a.cancel(first);other.cancel(second);
        long scheduler=ExecutionContext.allocateRuntimeDomain();
        for(int i=0;i<1000;i++){
            var parent=a.newActorTaskExecution(scheduler);
            var child=a.newActorTaskExecution(scheduler,parent);
            check(child.parentExecution()==parent.id().execution()&&!child.id().equals(parent.id()));
            reject(SecurityException.class,()->other.newActorTaskExecution(scheduler,parent));
            var lookalike=ExecutionContext.actor(scheduler,parent.id().execution(),30,7,1,0,0);
            reject(SecurityException.class,()->a.newActorTaskExecution(scheduler,lookalike));
            reject(SecurityException.class,()->a.newActorTaskExecution(scheduler+1,parent));
            a.cancel(child);a.cancel(parent);
            reject(SecurityException.class,()->a.newActorTaskExecution(scheduler,parent));
        }
        System.out.println("parent_lineage=1000 foreign_stale_forged_wrong_scheduler_denials=4000 PASS");
        for(int i=0;i<10000;i++){
            var x=a.newActorTaskExecution(20);var y=a.newSynchronousExecution();
            var f=a.push(x,8);
            reject(IllegalArgumentException.class,()->a.pushInitialized(x,2,new byte[3]));
            check(a.liveFrames()==1&&a.usedBytes()==8&&!a.isPoisoned());
            var prefix=new byte[]{42};var g=a.pushInitialized(x,16,prefix);prefix[0]=99;
            check(Arrays.equals(a.read(x,g,0,2),new byte[]{42,0}));
            var peer=a.push(y,8);
            var fake=ExecutionContext.actor(x.id().runtimeDomain(),x.id().execution(),30,7,1,0,0);
            reject(SecurityException.class,()->a.read(fake,g,0,1));reject(SecurityException.class,()->a.push(fake,1));a.cancel(fake);forged+=3;
            check(a.liveFrames()==3&&a.usedBytes()==32);a.write(x,g,0,new byte[]{42});a.suspend(x,g);
            a.write(y,peer,0,new byte[]{7});a.cancel(y);a.resume(x,g);check(Arrays.equals(a.read(x,g,0,1),new byte[]{42}));
            a.pop(x,g);check(Arrays.equals(a.read(x,f,0,8),new byte[8]));a.pop(x,f);a.cancel(x);
            reject(SecurityException.class,()->a.push(x,1));reject(SecurityException.class,()->a.read(x,f,0,1));stale+=2;
            check(a.liveFrames()==0&&a.usedBytes()==0&&!a.isPoisoned());
        }
        other.retireQuiesced();
        check(a.peakBytes()==32);var z=a.newActorTaskExecution(20);a.cancel(z);reject(SecurityException.class,()->a.push(z,1));a.retireQuiesced();check(a.isRetired());
        reject(IllegalStateException.class,()->a.newSynchronousExecution());
        var b=new ActorFrameArena(origin.allocationDomain(),1,8);var x=b.newSynchronousExecution();var f=b.push(x,8);reject(ActorFrameArena.BudgetExceeded.class,()->b.push(x,1));b.pop(x,f);check(b.usedBytes()==0&&b.isPoisoned());
        var c=new ActorFrameArena(origin.allocationDomain(),2,16);var q=c.newSynchronousExecution();var bottom=c.push(q,8);c.push(q,8);reject(IllegalStateException.class,()->c.pop(q,bottom));c.cancel(q);check(c.usedBytes()==0&&c.isPoisoned());
        System.out.println("initialized_push=10000 invalid_prefix_rollback=10000 leaf_capability_structure=PASS");
        System.out.printf("cycles=10000 frames=30000 stale=%d forged=%d quota_lifo_retirement=PASS%n",stale,forged);
    }
}
