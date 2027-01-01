package dev.oreslang.runtime;

import java.io.IOException;
import java.io.OutputStream;
import org.graalvm.jniutils.JNI;
import org.graalvm.jniutils.JNIMethodScope;
import org.graalvm.jniutils.JNIUtil;
import org.graalvm.word.WordFactory;

/**
 * An output stream of the host, for a context in a polyglot isolate. There, each call goes to the host's JVM, and Truffle
 * allows it only on a thread that the host called into. The output worker and actor threads are threads of the isolate, so
 * without this their output is refused with "Not in the scope of an JNI method call". Such a thread is attached to the host
 * for the length of one call. So none stays attached after the context, and nothing has to run when a thread ends.
 */
final class IsolateHostStream extends OutputStream {
    private final OutputStream host;
    private final JNI.JavaVM vm;

    private IsolateHostStream(OutputStream host, JNI.JavaVM vm) {
        this.host = host;
        this.vm = vm;
    }

    /** Called on the thread that creates the context. Without an isolate it returns the stream as it is. */
    static OutputStream of(OutputStream host) {
        if (!NativeBuildMode.ISOLATE) return host;
        JNIMethodScope scope = JNIMethodScope.scopeOrNull();
        if (scope == null) return host; // created by a thread of the isolate, which cannot find the host's JVM
        JNI.JavaVM vm = JNIUtil.GetJavaVM(scope.getEnv());
        if (vm.isNull()) throw new IllegalStateException("the host JVM of this isolate is unavailable");
        return new IsolateHostStream(host, vm);
    }

    @FunctionalInterface
    private interface Call {
        void run() throws IOException;
    }

    private void onHost(Call call) throws IOException {
        if (JNIMethodScope.scopeOrNull() != null) {
            call.run();
            return;
        }
        JNI.JNIEnv env = JNIUtil.GetEnv(vm);
        boolean attached = env.isNull();
        if (attached) {
            env = JNIUtil.attachCurrentThread(vm, true, Thread.currentThread().getName(), WordFactory.nullPointer());
            if (env.isNull()) throw new IOException("cannot attach to the host JVM");
        }
        try (JNIMethodScope scope = new JNIMethodScope("atto host output", env)) {
            call.run();
        } finally {
            if (attached) JNIUtil.DetachCurrentThread(vm);
        }
    }

    @Override public void write(int value) throws IOException {
        onHost(() -> host.write(value));
    }

    @Override public void write(byte[] bytes, int offset, int length) throws IOException {
        onHost(() -> host.write(bytes, offset, length));
    }

    @Override public void flush() throws IOException {
        onHost(host::flush);
    }

    @Override public void close() throws IOException {
        onHost(host::close);
    }
}
