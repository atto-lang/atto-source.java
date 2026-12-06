package dev.oreslang.runtime;

/** Thread-confined FIFO. Prepare may allocate; submitting a prepared node does not grow storage. */
final class TaskCancellationDispatch {
    private static final ThreadLocal<Queue> CURRENT = new ThreadLocal<>();

    private TaskCancellationDispatch() { }

    // Between prepare and submit/discard, the caller must not invoke guest code
    // or another prepare on the same thread (except during an active drain).
    static Prepared prepare(Runnable action) {
        java.util.Objects.requireNonNull(action);
        Queue queue = CURRENT.get();
        boolean root = queue == null;
        if (root) queue = new Queue();
        Prepared node = new Prepared(queue, action, root);
        if (root) CURRENT.set(queue);
        return node;
    }

    static void dispatch(Runnable action) {
        prepare(action).submit();
    }

    private static final class Queue {
        Prepared head;
        Prepared tail;

        void append(Prepared node) {
            if (tail == null) head = node;
            else tail.next = node;
            tail = node;
        }

        Prepared take() {
            Prepared node = head;
            head = node.next;
            node.next = null;
            if (head == null) tail = null;
            return node;
        }
    }

    static final class Prepared {
        private final Queue queue;
        private final boolean root;
        private Runnable action;
        private Prepared next;
        private boolean settled;

        private Prepared(Queue queue, Runnable action, boolean root) {
            this.queue = queue;
            this.action = action;
            this.root = root;
        }

        void discard() {
            if (settled) throw new IllegalStateException("dispatch already settled");
            settled = true;
            action = null;
            if (root) CURRENT.remove();
        }

        void submit() {
            if (settled) throw new IllegalStateException("dispatch already settled");
            settled = true;
            queue.append(this);
            if (!root) return;
            Error firstFatal = null;
            try {
                while (queue.head != null) {
                    Prepared node = queue.take();
                    Runnable call = node.action;
                    node.action = null;
                    try {
                        call.run();
                    } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                        if (firstFatal == null) firstFatal = fatal;
                    }
                }
                if (firstFatal != null) throw firstFatal;
            } finally {
                CURRENT.remove();
            }
        }
    }
}
