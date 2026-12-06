import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

public final class CheckSupervisorPolicyPath {
    private static final ActorMiddlewarePipeline.Envelope REQUEST = new ActorMiddlewarePipeline.Envelope("request",Map.of());
    private static final ActorMiddlewarePipeline.Phase SUP = ActorMiddlewarePipeline.Phase.SUPERVISOR;
    private static final ActorMiddlewarePipeline.Phase ACT = ActorMiddlewarePipeline.Phase.ACTOR;
    private static void require(boolean b) { if(!b) throw new AssertionError("policy snapshot invariant"); }
    private static void invalid(Runnable r) {
        try { r.run(); throw new AssertionError("invalid path accepted"); }
        catch (IllegalArgumentException expected) { /* expected */ }
    }
    private static ActorMiddlewarePipeline.Stage stage(String name, ActorMiddlewarePipeline.Phase phase, List<String> log) {
        return new ActorMiddlewarePipeline.Stage(new ActorMiddlewarePipeline.Key(name,"1"),phase,(r,n)->{
            log.add(name+":in"); return n.proceed(r).thenApply(v->{log.add(name+":out");return v;});
        },false);
    }
    private static ActorMiddlewareValuePipeline.Stage<String> typed(String name, ActorMiddlewarePipeline.Phase phase, List<String> log) {
        return ActorMiddlewareValuePipeline.Stage.around(new ActorMiddlewarePipeline.Key(name,"1"),phase,(r,d,n)->{
            log.add(name+":in");return n.proceed(r,d).thenApply(v->{log.add(name+":out");return v;});
        },false);
    }
    private static ActorMiddlewarePipeline.Outcome ok() { return new ActorMiddlewarePipeline.Outcome(200,"ok"); }
    private static int untyped() {
        var log = new ArrayList<String>();
        var root = new ArrayList<>(List.of(stage("root",SUP,log)));
        var branch = new ArrayList<>(List.of(stage("branch",SUP,log)));
        var path = new ArrayList<List<ActorMiddlewarePipeline.Stage>>(List.of(root,branch));
        var terminal = new CompletableFuture<ActorMiddlewarePipeline.Outcome>();
        var old = ActorMiddlewarePipeline.fromSupervisorPath(path,List.of(stage("actor",ACT,log)),Set.of(),r->{log.add("receive");return terminal;});
        var siblingLog = new ArrayList<String>();
        var sibling = ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(stage("root",SUP,siblingLog)),List.of(stage("sibling",SUP,siblingLog))),List.of(),Set.of(),r->CompletableFuture.completedFuture(ok()));
        var pending = old.invoke(REQUEST,()->false).toCompletableFuture();
        require(!pending.isDone());
        root.clear(); root.add(stage("newroot",SUP,log)); branch.clear(); branch.add(stage("newbranch",SUP,log));
        var replacement=ActorMiddlewarePipeline.fromSupervisorPath(path,List.of(),Set.of(),r->CompletableFuture.completedFuture(ok()));
        path.clear(); root.clear(); branch.clear();
        replacement.invoke(REQUEST,()->false).toCompletableFuture().join();
        terminal.complete(ok()); pending.join();
        require(log.equals(List.of("root:in","branch:in","actor:in","receive","newroot:in","newbranch:in","newbranch:out","newroot:out","actor:out","branch:out","root:out")));
        sibling.invoke(REQUEST,()->false).toCompletableFuture().join();
        require(siblingLog.equals(List.of("root:in","sibling:in","sibling:out","root:out")));
        var calls=new AtomicInteger();
        var deny=new ActorMiddlewarePipeline.Stage(new ActorMiddlewarePipeline.Key("deny","1"),SUP,(r,n)->CompletableFuture.completedFuture(new ActorMiddlewarePipeline.Outcome(403,"denied")),false);
        var denied=ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(deny),List.of(stage("branch",SUP,log))),List.of(),Set.of(),r->{calls.incrementAndGet();return CompletableFuture.completedFuture(ok());});
        require(denied.invoke(REQUEST,()->false).toCompletableFuture().join().status()==403&&calls.get()==0);
        var s=stage("root",SUP,log);
        ActorMiddlewarePipeline.Terminal t=r->CompletableFuture.completedFuture(ok());
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(List.of(),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(Collections.nCopies(65,List.of()),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(List.of(Collections.nCopies(9,s),Collections.nCopies(8,s)),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(s),List.of(s)),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(stage("wrong",ACT,log))),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewarePipeline.fromSupervisorPath(List.of(List.of(s)),List.of(),Set.of(new ActorMiddlewarePipeline.Key("missing","1")),t));
        var max= new ArrayList<ActorMiddlewarePipeline.Stage>(); for(int i=0;i<16;i++) max.add(stage("s"+i,SUP,new ArrayList<>()));
        require(ActorMiddlewarePipeline.fromSupervisorPath(List.of(max.subList(0,8),max.subList(8,16)),List.of(),Set.of(),t).invoke(REQUEST,()->false).toCompletableFuture().join().status()==200);
        return 10;
    }
    private static int typedChecks() {
        var log=new ArrayList<String>();
        var root=new ArrayList<>(List.of(typed("root",SUP,log)));
        var branch=new ArrayList<>(List.of(typed("branch",SUP,log)));
        var path=new ArrayList<List<ActorMiddlewareValuePipeline.Stage<String>>>(List.of(root,branch));
        var terminal=new CompletableFuture<String>();
        var old=ActorMiddlewareValuePipeline.fromSupervisorPath(path,List.of(typed("actor",ACT,log)),Set.of(),r->{log.add("receive");return terminal;});
        var siblingLog=new ArrayList<String>();
        var sibling=ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(typed("root",SUP,siblingLog)),List.of(typed("sibling",SUP,siblingLog))),List.of(),Set.of(),r->CompletableFuture.completedFuture("ok"));
        var pending=old.invoke(REQUEST,()->false).toCompletableFuture(); require(!pending.isDone());
        root.clear();root.add(typed("newroot",SUP,log));branch.clear();branch.add(typed("newbranch",SUP,log));
        var replacement=ActorMiddlewareValuePipeline.fromSupervisorPath(path,List.of(),Set.of(),r->CompletableFuture.completedFuture("ok"));
        path.clear();root.clear();branch.clear();
        replacement.invoke(REQUEST,()->false).toCompletableFuture().join(); terminal.complete("ok");pending.join();
        require(log.equals(List.of("root:in","branch:in","actor:in","receive","newroot:in","newbranch:in","newbranch:out","newroot:out","actor:out","branch:out","root:out")));
        sibling.invoke(REQUEST,()->false).toCompletableFuture().join();require(siblingLog.equals(List.of("root:in","sibling:in","sibling:out","root:out")));
        var calls=new AtomicInteger();
        var deny=ActorMiddlewareValuePipeline.Stage.<String>value(new ActorMiddlewarePipeline.Key("deny","1"),SUP,(r,d)->CompletableFuture.completedFuture(new ActorMiddlewareValuePipeline.Reject<>(403,"denied")),false);
        var denied=ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(deny),List.of(typed("branch",SUP,log))),List.of(),Set.of(),r->{calls.incrementAndGet();return CompletableFuture.completedFuture("ok");});
        require(denied.invoke(REQUEST,()->false).toCompletableFuture().join() instanceof ActorMiddlewareValuePipeline.Reject<?> && calls.get()==0);
        var s=typed("root",SUP,log);ActorMiddlewareValuePipeline.Terminal<String> t=r->CompletableFuture.completedFuture("ok");
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(Collections.nCopies(65,List.of()),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(Collections.nCopies(9,s),Collections.nCopies(8,s)),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(s),List.of(s)),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(typed("wrong",ACT,log))),List.of(),Set.of(),t));
        invalid(()->ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(List.of(s)),List.of(),Set.of(new ActorMiddlewarePipeline.Key("missing","1")),t));
        var max=new ArrayList<ActorMiddlewareValuePipeline.Stage<String>>();for(int i=0;i<16;i++) max.add(typed("s"+i,SUP,new ArrayList<>()));
        require(ActorMiddlewareValuePipeline.fromSupervisorPath(List.of(max.subList(0,8),max.subList(8,16)),List.of(),Set.of(),t).invoke(REQUEST,()->false).toCompletableFuture().join() instanceof ActorMiddlewareValuePipeline.Reply<?>);
        return 10;
    }
    public static void main(String[] args) { System.out.println("PASS: "+(untyped()+typedChecks())+" typed/untyped supervisor path scenarios"); }
}
