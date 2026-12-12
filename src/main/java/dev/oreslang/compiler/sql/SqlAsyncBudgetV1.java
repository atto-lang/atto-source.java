package dev.oreslang.compiler.sql;

import java.util.concurrent.Semaphore;

/** Shared host operation credits. Separate cleanup capacity prevents read saturation blocking all closes. */
public final class SqlAsyncBudgetV1 {
    private final Semaphore reads, closes;
    public SqlAsyncBudgetV1(int readLimit, int closeLimit) {
        if (readLimit < 1 || readLimit > 4096 || closeLimit < 1 || closeLimit > 4096)
            throw new IllegalArgumentException("E_SQL_ASYNC_BUDGET_LIMIT");
        reads = new Semaphore(readLimit);
        closes = new Semaphore(closeLimit);
    }
    boolean acquire(boolean cleanup) { return (cleanup ? closes : reads).tryAcquire(); }
    void release(boolean cleanup) { (cleanup ? closes : reads).release(); }
    public int availableReads() { return reads.availablePermits(); }
    public int availableCloses() { return closes.availablePermits(); }
}
