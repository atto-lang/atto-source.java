import dev.oreslang.runtime.ActorMiddlewarePipeline;
import dev.oreslang.runtime.ActorMiddlewareValuePipeline;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Exhaustive bounded path partitions and ancestor-denial positions against actual host pipelines. */
public final class CheckSupervisorPathExhaustive {
    private static final ActorMiddlewarePipeline.Envelope REQ = new ActorMiddlewarePipeline.Envelope("request", Map.of());
    private static final ActorMiddlewarePipeline.Phase SUP = ActorMiddlewarePipeline.Phase.SUPERVISOR;
    private static int paths;
    private static int cases;
    private static void require(boolean b) { if (!b) throw new AssertionError("path refinement mismatch"); }
    private static List<String> expected(int size, int deny) {
        var log = new ArrayList<String>();
        int last = deny < 0 ? size - 1 : deny;
        for (int i=0;i<=last;i++) log.add("in"+i);
        if (deny < 0) log.add("receive");
        for (int i=deny<0?last:last-1;i>=0;i--) log.add("out"+i);
        return log;
    }
    private static void check(int[] levels, int size, int deny) {
        var a = new ArrayList<String>();
        var b = new ArrayList<String>();
        var path = new ArrayList<List<ActorMiddlewarePipeline.Stage>>();
        var typed = new ArrayList<List<ActorMiddlewareValuePipeline.Stage<String>>>();
        int next=0;
        for (int count : levels) {
            var level = new ArrayList<ActorMiddlewarePipeline.Stage>();
            var typedLevel = new ArrayList<ActorMiddlewareValuePipeline.Stage<String>>();
            for (int j=0;j<count;j++) {
                final int i=next++;
                var key=new ActorMiddlewarePipeline.Key("s"+i,"1");
                level.add(new ActorMiddlewarePipeline.Stage(key,SUP,(r,n)->{
                    a.add("in"+i);
                    if(i==deny) return CompletableFuture.completedFuture(new ActorMiddlewarePipeline.Outcome(403,"deny"));
                    return n.proceed(r).thenApply(v->{a.add("out"+i);return v;});
                },false));
                typedLevel.add(ActorMiddlewareValuePipeline.Stage.around(key,SUP,(r,d,n)->{
                    b.add("in"+i);
                    if(i==deny) return CompletableFuture.completedFuture(new ActorMiddlewareValuePipeline.Reject<>(403,"deny"));
                    return n.proceed(r,d).thenApply(v->{b.add("out"+i);return v;});
                },false));
            }
            path.add(level);typed.add(typedLevel);
        }
        require(next==size);
        var p=ActorMiddlewarePipeline.fromSupervisorPath(path,List.of(),Set.of(),r->{a.add("receive");return CompletableFuture.completedFuture(new ActorMiddlewarePipeline.Outcome(200,"ok"));});
        var q=ActorMiddlewareValuePipeline.fromSupervisorPath(typed,List.of(),Set.of(),r->{b.add("receive");return CompletableFuture.completedFuture("ok");});
        var x=p.invoke(REQ,()->false).toCompletableFuture().join();
        var y=q.invoke(REQ,()->false).toCompletableFuture().join();
        require(x.status()==(deny<0?200:403));
        require(deny<0?y instanceof ActorMiddlewareValuePipeline.Reply<?>:y instanceof ActorMiddlewareValuePipeline.Reject<?>);
        require(a.equals(expected(size,deny)) && b.equals(a));
        cases+=2;
    }
    private static void enumerate(int[] levels,int index,int remaining,int size) {
        if(index==levels.length-1) {
            levels[index]=remaining;
            paths++;
            for(int deny=-1;deny<size;deny++)check(levels,size,deny);
            return;
        }
        for(int k=0;k<=remaining;k++) { levels[index]=k;enumerate(levels,index+1,remaining-k,size); }
    }
    public static void main(String[] args) {
        for(int depth=1;depth<=4;depth++)for(int size=0;size<=5;size++)enumerate(new int[depth],0,size,size);
        require(paths==209 && cases==2016);
        System.out.printf("PASS: %d path partitions, %d typed/untyped cases%n",paths,cases);
    }
}
