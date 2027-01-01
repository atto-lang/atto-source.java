package dev.atto.tenancy;

import java.lang.ref.Cleaner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs tenant VMs inside this process, on the core that every Atto backend shares ({@code libtenantvm}, from
 * atto-source.llvm). Guests run on the core's own threads, never on a thread of the JVM, and only see their own memory.
 *
 * <p>Every method here and in the other classes may be used from any thread. Objects can be closed in any order.
 */
public final class TenantVmHost implements AutoCloseable {
    static final Cleaner CLEANER = Cleaner.create();

    private final TenantVmCore core;
    private final TenantVmCore.Handle handle;
    private final AtomicBoolean closed = new AtomicBoolean(); // the handle itself stays open while a tenant uses it
    private final Cleaner.Cleanable cleanable;
    private final BesideGuests besideGuests;
    private final Predictors predictors;

    /**
     * @param corePath absolute path of libtenantvm. A process can use only one.
     * @param carriers threads that run guests
     * @param maxTenants tenants that can be open at once
     */
    public TenantVmHost(Path corePath, int carriers, int maxTenants) {
        this(corePath, carriers, maxTenants, CoreScheduling.OFF);
    }

    /** As {@link #TenantVmHost(Path, int, int)}, and says what may run beside a guest. */
    public TenantVmHost(Path corePath, int carriers, int maxTenants, CoreScheduling coreScheduling) {
        this(corePath, carriers, maxTenants, coreScheduling, PredictorFlush.OFF);
    }

    /** As {@link #TenantVmHost(Path, int, int)}, and says what may run beside a guest and what a processor remembers of it. */
    public TenantVmHost(Path corePath, int carriers, int maxTenants, CoreScheduling coreScheduling, PredictorFlush predictorFlush) {
        Objects.requireNonNull(coreScheduling);
        Objects.requireNonNull(predictorFlush);
        if (carriers <= 0 || maxTenants <= 0) throw new IllegalArgumentException("carriers and maxTenants must be positive");
        core = TenantVmCore.use(corePath);
        handle = core.hostNew(carriers, maxTenants, coreScheduling, predictorFlush);
        if (handle == null)
            throw new IllegalStateException("the tenant-VM core could not start"
                    + (coreScheduling == CoreScheduling.REQUIRED ? ", or this system cannot schedule cores" : "")
                    + (predictorFlush == PredictorFlush.REQUIRED ? ", or this system cannot flush branch predictors" : ""));
        cleanable = CLEANER.register(this, handle::release);
        besideGuests = core.besideGuests(handle);
        predictors = core.predictors(handle);
    }

    /** As it was when the host started. */
    public BesideGuests besideGuests() {
        return besideGuests;
    }

    /** As it was when the host started. If a flush fails later, the process ends. */
    public Predictors predictors() {
        return predictors;
    }

    /**
     * Admits a lowered guest library by its SHA-256. Loading a library already runs its code, so an untrusted one is
     * refused before the file is opened.
     */
    public TenantGuest loadGuest(Path file, String sha256, GuestTrust trust) {
        checkOpen();
        if (trust != GuestTrust.REVIEWED)
            throw new UnsupportedOperationException("untrusted guests are refused until the tenant-VM core has passed its security review");
        TenantVmCore.Handle guest = core.guestLoad(checkText(file.toString()), checkText(sha256));
        if (guest == null) throw new IllegalArgumentException(file + " is not a guest library with that SHA-256");
        return new TenantGuest(guest);
    }

    /**
     * Reads the types of a guest whose actors take typed messages. They stay valid without the host and the guest.
     *
     * @param actorsJson the text of {@code actors.json}, which is next to the guest's library
     * @param sha256 the digest that the library was loaded with. The file of another build is refused.
     * @throws ValueRefusedException that says what does not fit
     */
    public ActorTypes readActorTypes(String actorsJson, String sha256) {
        checkOpen();
        return new ActorTypes(core, actorsJson, checkText(sha256));
    }

    /** The core's own defaults. */
    public TenantLimits defaultLimits() {
        return core.defaultLimits();
    }

    /** As {@link #open(String, TenantGuest, TenantLimits)}, with the default limits and this CPU time for one turn. */
    public TenantVm open(String tenantId, TenantGuest guest, Duration turnDeadline) {
        if (turnDeadline.compareTo(Duration.ofMillis(1)) < 0 || turnDeadline.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0)
            throw new IllegalArgumentException("bad turn deadline " + turnDeadline);
        return open(tenantId, guest, defaultLimits().withTurnDeadlineMs((int) turnDeadline.toMillis()));
    }

    /**
     * @param tenantId up to 128 ASCII letters, digits, and the characters {@code . _ -}
     * @throws TenantVmException if the core refused, for example because the tenant is already open
     */
    public TenantVm open(String tenantId, TenantGuest guest, TenantLimits limits) {
        checkOpen();
        Objects.requireNonNull(guest);
        TenantVmStatus[] status = new TenantVmStatus[1];
        TenantVmCore.Handle vm = core.openGuest(handle, checkText(tenantId), guest.handle, limits, status);
        if (vm == null) throw new TenantVmException("cannot open tenant " + tenantId, status[0]);
        return new TenantVm(core, vm);
    }

    /**
     * Accepts no more tenants. Open ones go on, and the core stops once they and their actors are closed. Close all of them
     * before you tear down a Graal isolate. Whatever is still open then goes on running until the process ends.
     */
    @Override
    public void close() {
        closed.set(true);
        cleanable.clean();
    }

    TenantVmCore core() {
        return core;
    }
    TenantVmCore.Handle open() {
        checkOpen();
        return handle;
    }

    private void checkOpen() {
        if (closed.get()) throw new IllegalStateException("the host is closed");
    }

    // C would cut the text at a NUL, and then two different tenants could end up with one name.
    private static String checkText(String text) {
        if (text.indexOf('\0') >= 0) throw new IllegalArgumentException("must not contain NUL");
        return text;
    }
}
