package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Bounded per-runtime physical actor turns, including executor handoff.
 * Independently scheduled tasks and other runtimes are not covered. */
final class ActorPhysicalTurnGate {
    private static final int WAITING=0, RUNNING=1, REJECTED=2, FINISHED=3;
    private static final class Pending {
        final Runnable task;
        final Consumer<Runnable> submit;
        final Consumer<Throwable> reject;
        final AtomicBoolean physicalStart;
        // All claims and links are protected by the gate monitor.
        int claim=WAITING;
        Pending previous, next;
        Pending(Runnable task, Consumer<Runnable> submit, Consumer<Throwable> reject,
                AtomicBoolean physicalStart) {
            this.task=task; this.submit=submit; this.reject=reject; this.physicalStart=physicalStart;
        }
    }
    private final int maximum, queuedLimit;
    private final ArrayDeque<Pending> pending=new ArrayDeque<>();
    private Pending handedOff;
    private int admitted, peak;
    private boolean closed;

    ActorPhysicalTurnGate(int maximum,int queuedLimit) {
        if(maximum<1||queuedLimit<1)throw new IllegalArgumentException("invalid physical actor turn budget");
        this.maximum=maximum; this.queuedLimit=queuedLimit;
    }
    int maximum(){return maximum;}
    synchronized int peak(){return peak;}
    synchronized int queued(){return pending.size();}
    synchronized int admitted(){return admitted;}

    // Intrusive list: retain executor-submitted but unstarted turns without
    // a separate allocation. Transfer and release occur under one monitor.
    private void attach(Pending item){
        item.previous=null;item.next=handedOff;
        if(handedOff!=null)handedOff.previous=item;
        handedOff=item;++admitted;peak=Math.max(peak,admitted);
    }
    private void detach(Pending item){
        if(item.previous==null)handedOff=item.next;else item.previous.next=item.next;
        if(item.next!=null)item.next.previous=item.previous;
        item.previous=null;item.next=null;--admitted;
    }
    private Pending transfer(Pending item){
        detach(item);
        if(closed||pending.isEmpty())return null;
        Pending next=pending.removeFirst();attach(next);return next;
    }
    void dispatch(Runnable task,Consumer<Runnable> submit,Consumer<Throwable> reject){
        dispatchInternal(task,submit,reject,null);
    }
    private void dispatchInternal(Runnable task,Consumer<Runnable> submit,
                                  Consumer<Throwable> reject,AtomicBoolean physicalStart){
        Pending item=new Pending(Objects.requireNonNull(task),Objects.requireNonNull(submit),
                Objects.requireNonNull(reject),physicalStart);
        synchronized(this){
            if(closed)throw new RejectedExecutionException("actor turn gate closed");
            if(admitted>=maximum){
                if(pending.size()>=queuedLimit)throw new RejectedExecutionException("actor turn gate backlog exhausted");
                pending.addLast(item);return;
            }
            attach(item);
        }
        launch(item);
    }
    /** Region pins survive until rejection or physical callback completion. */
    void dispatchPinned(ReusableLongStateRegion region,Runnable task,
                        Consumer<Runnable> submit,Consumer<Throwable> reject){
        Objects.requireNonNull(region,"region");Objects.requireNonNull(task,"task");
        Objects.requireNonNull(submit,"submit");Objects.requireNonNull(reject,"reject");
        AtomicBoolean released=new AtomicBoolean(),started=new AtomicBoolean();
        long ticket=region.pin();
        try {
            dispatchInternal(()->{
                try {
                    if(!region.claimPinnedTurn(ticket)){
                        reject.accept(new RejectedExecutionException("region retired before pinned turn entry"));return;
                    }
                    task.run();
                } finally {if(released.compareAndSet(false,true))region.releasePin(ticket);}
            },submit,failure->{
                try{reject.accept(failure);}
                finally{if(released.compareAndSet(false,true))region.releasePin(ticket);}
            },started);
        } catch(RuntimeException|Error failure){
            if(!started.get()&&released.compareAndSet(false,true))region.releasePin(ticket);
            throw failure;
        }
    }
    private void enter(Pending item){
        synchronized(this){
            if(item.claim!=WAITING)return;
            // close() revokes every handed-off WAITING item under this lock.
            item.claim=RUNNING;
            if(item.physicalStart!=null)item.physicalStart.set(true);
        }
        try{item.task.run();}
        finally{
            Pending next;
            synchronized(this){item.claim=FINISHED;next=transfer(item);}
            if(next!=null)launch(next);
        }
    }
    private static void notifyReject(Pending item,Throwable failure){
        try{item.reject.accept(failure);}catch(Throwable ignored){/* never strand successor */}
    }
    private void launch(Pending first){
        // Submitters are expected to enqueue, not recursively run guest work.
        // Iterative failure draining preserves bounded stack use on rejection.
        Pending item=first;
        while(item!=null){
            synchronized(this){if(item.claim!=WAITING)return;}
            try{
                Pending accepted=item;
                item.submit.accept(()->enter(accepted));return;
            }catch(RuntimeException|Error failure){
                Pending next;
                synchronized(this){
                    if(item.claim==RUNNING||item.claim==FINISHED)throw failure;
                    if(item.claim==REJECTED)return; // close won; observer already owned
                    item.claim=REJECTED;next=transfer(item);
                }
                notifyReject(item,failure);item=next;
            }
        }
    }
    /** Revokes every unstarted turn, even if an executor drops its Runnable.
     * Running turns retain their permit/pin until physical unwind. */
    void close(){
        Pending rejected=null,tail=null;
        synchronized(this){
            if(closed)return;
            closed=true;
            while(!pending.isEmpty()){
                Pending item=pending.removeFirst();item.claim=REJECTED;
                if(tail==null)rejected=item;else tail.next=item;tail=item;
            }
            for(Pending item=handedOff;item!=null;){
                Pending next=item.next;
                if(item.claim==WAITING){
                    item.claim=REJECTED;detach(item);
                    if(tail==null)rejected=item;else tail.next=item;tail=item;
                }
                item=next;
            }
        }
        while(rejected!=null){
            Pending item=rejected;rejected=item.next;item.next=null;
            notifyReject(item,new RejectedExecutionException("actor turn gate closed"));
        }
    }
}
