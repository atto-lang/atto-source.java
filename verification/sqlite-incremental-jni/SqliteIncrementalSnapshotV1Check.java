import java.nio.file.Files;
import java.nio.file.Path;

/** Standalone trusted, thread-confined host witness; not guest FFI. */
public final class SqliteIncrementalSnapshotV1Check {
    static { System.loadLibrary("atto_sqlite_incremental_jni"); }
    private static native long open(String path);
    private static native int put(long driver, long now, int id);
    private static native int tick(long driver, long now, int pages);
    private static native int cancel(long driver, long now);
    private static native int drain(long driver, long now);
    private static native int finish(long driver);
    private static native void close(long driver);
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("incremental snapshot ABI mismatch");
    }
    private static final class Driver implements AutoCloseable {
        private long handle;
        Driver(Path path) { handle = open(path.toString()); check(handle != 0); }
        int put(long now, int id) { return SqliteIncrementalSnapshotV1Check.put(handle,now,id); }
        int tick(long now, int pages) { return SqliteIncrementalSnapshotV1Check.tick(handle,now,pages); }
        int cancel(long now) { return SqliteIncrementalSnapshotV1Check.cancel(handle,now); }
        int drain(long now) { return SqliteIncrementalSnapshotV1Check.drain(handle,now); }
        int finish() {
            int rc=SqliteIncrementalSnapshotV1Check.finish(handle);
            if(rc==0)handle=0;
            return rc;
        }
        public void close(){if(handle!=0){SqliteIncrementalSnapshotV1Check.close(handle);handle=0;}}
    }
    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("atto-incremental-jni-"),db=dir.resolve("db");
        try {
            try(Driver d=new Driver(db)){
                check(d.put(1,1)==0);
                check(d.tick(1,128)==3);
                check(d.put(2,2)==0);
                check(d.tick(2,1)==9);
                check(d.put(2,3)==9);
                check(d.cancel(2)==4);
                check(d.tick(4,1)==2);
            }
            try(Driver d=new Driver(db)){
                check(d.put(1,1)==1);
                check(d.put(1,2)==0);
                check(d.drain(1)==9);
                check(d.finish()==9);
                int rc=9,batches=0;
                while(rc==9){check(++batches<=128);rc=d.tick(1,1);}
                check(rc==3);
                check(d.finish()==0);
            }
            try(Driver d=new Driver(db)){
                check(d.put(1,2)==1);
                check(d.put(1,3)==0);
            }
            System.out.println("Java JNI incremental copy, cancellation, drain and durable replay passed");
        } finally {Files.deleteIfExists(db);Files.deleteIfExists(dir);}
    }
}
