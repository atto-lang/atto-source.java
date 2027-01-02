#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L
#if defined(__APPLE__)
/* Keep Darwin's pthread/Mach extensions visible alongside POSIX APIs. */
#define _DARWIN_C_SOURCE
#endif

#include <jni.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sched.h>
#include <stdatomic.h>
#if defined(__linux__)
#include <sys/syscall.h>
#include <unistd.h>
#endif
#if defined(__APPLE__)
#include <mach/mach.h>
#include <mach/thread_info.h>
#include <mach/thread_act.h>
#endif

typedef struct ores_carrier_pool ores_carrier_pool;
static uint64_t pthread_cpu_time_nanos(pthread_t pthread);

typedef struct {
    ores_carrier_pool *pool;
    int slot;
    char *name;
} ores_carrier_arg;

struct ores_carrier_pool {
    JavaVM *jvm;
    jobject executor;
    jmethodID carrier_loop;
    jmethodID carriers_joined;
    pthread_t *threads;
    ores_carrier_arg *args;
    int max_threads;
    int desired_threads;
    int started;
    int shutdown;
    int attach_ready_count;
    int attach_failures;
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    /* calloc() starts these at zero. Destroy only successfully initialized
     * synchronization primitives on every pre-pthread error path. */
    int mutex_initialized;
    int condition_initialized;
};

static void throw_illegal_state(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) (*env)->ThrowNew(env, cls, message);
}

static char *copy_thread_name(const char *prefix, int slot) {
    size_t prefix_len = strlen(prefix);
    size_t size = prefix_len + 32;
    char *name = (char *)calloc(size, 1);
    if (name == NULL) return NULL;
    snprintf(name, size, "%s%d", prefix, slot + 1);
    return name;
}

static void *carrier_main(void *raw) {
    ores_carrier_arg *arg = (ores_carrier_arg *)raw;
    ores_carrier_pool *pool = arg->pool;

    pthread_mutex_lock(&pool->mutex);
    while (!pool->started && !pool->shutdown) {
        pthread_cond_wait(&pool->condition, &pool->mutex);
    }
    int should_stop = pool->shutdown;
    pthread_mutex_unlock(&pool->mutex);
    if (should_stop) return NULL;

    JNIEnv *env = NULL;
    JavaVMAttachArgs attach;
    memset(&attach, 0, sizeof(attach));
    attach.version = JNI_VERSION_1_8;
    attach.name = arg->name;
    attach.group = NULL;

    jint status = (*pool->jvm)->AttachCurrentThreadAsDaemon(
            pool->jvm, (void **)&env, &attach);

    pthread_mutex_lock(&pool->mutex);
    pool->attach_ready_count++;
    if (status != JNI_OK || env == NULL) pool->attach_failures++;
    pthread_cond_broadcast(&pool->condition);
    pthread_mutex_unlock(&pool->mutex);
    if (status != JNI_OK || env == NULL) return NULL;

    (*env)->CallVoidMethod(env, pool->executor, pool->carrier_loop, (jint)arg->slot);

    if ((*env)->ExceptionCheck(env)) {
        // Surface an unexpected executor-boundary failure before detaching.
        // Actor turn failures should normally be contained in Java.
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }

    (*pool->jvm)->DetachCurrentThread(pool->jvm);
    return NULL;
}

static void free_pool(JNIEnv *env, ores_carrier_pool *pool) {
    if (pool == NULL) return;
    if (pool->executor != NULL) (*env)->DeleteGlobalRef(env, pool->executor);
    if (pool->args != NULL) {
        for (int i = 0; i < pool->max_threads; i++) free(pool->args[i].name);
    }
    free(pool->args);
    free(pool->threads);
    if (pool->condition_initialized) pthread_cond_destroy(&pool->condition);
    if (pool->mutex_initialized) pthread_mutex_destroy(&pool->mutex);
    free(pool);
}

JNIEXPORT jlong JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCreate(
        JNIEnv *env,
        jclass cls,
        jobject executor,
        jint max_threads,
        jint desired_threads,
        jstring thread_prefix,
        jlong stack_bytes) {
    (void)cls;
    if (executor == NULL || thread_prefix == NULL) {
        throw_illegal_state(env, "native carrier executor/prefix cannot be null");
        return 0;
    }
    if (max_threads <= 0 || desired_threads <= 0 || desired_threads > max_threads) {
        throw_illegal_state(env, "invalid native carrier thread counts");
        return 0;
    }
    if (stack_bytes < 262144) {
        throw_illegal_state(env, "native carrier stack size must be at least 262144 bytes");
        return 0;
    }

    ores_carrier_pool *pool = (ores_carrier_pool *)calloc(1, sizeof(*pool));
    if (pool == NULL) {
        throw_illegal_state(env, "failed to allocate native carrier pool");
        return 0;
    }
    pool->max_threads = (int)max_threads;
    pool->desired_threads = (int)desired_threads;
    if (pthread_mutex_init(&pool->mutex, NULL) != 0) {
        free_pool(env, pool);
        throw_illegal_state(env, "failed to initialize native carrier mutex");
        return 0;
    }
    pool->mutex_initialized = 1;
    if (pthread_cond_init(&pool->condition, NULL) != 0) {
        free_pool(env, pool);
        throw_illegal_state(env, "failed to initialize native carrier condition");
        return 0;
    }
    pool->condition_initialized = 1;

    if ((*env)->GetJavaVM(env, &pool->jvm) != JNI_OK || pool->jvm == NULL) {
        free_pool(env, pool);
        throw_illegal_state(env, "JNI GetJavaVM failed");
        return 0;
    }

    pool->executor = (*env)->NewGlobalRef(env, executor);
    if (pool->executor == NULL) {
        free_pool(env, pool);
        throw_illegal_state(env, "failed to root native carrier executor");
        return 0;
    }

    jclass executor_class = (*env)->GetObjectClass(env, executor);
    if (executor_class == NULL) {
        free_pool(env, pool);
        return 0;
    }
    pool->carrier_loop = (*env)->GetMethodID(env, executor_class, "nativeCarrierLoop", "(I)V");
    if (pool->carrier_loop == NULL) {
        (*env)->DeleteLocalRef(env, executor_class);
        free_pool(env, pool);
        throw_illegal_state(env, "nativeCarrierLoop(int) JNI callback is missing");
        return 0;
    }
    /* Physical retirement is published only after the pthread reaper joins. */
    pool->carriers_joined = (*env)->GetMethodID(env, executor_class, "nativeCarriersJoined", "()V");
    (*env)->DeleteLocalRef(env, executor_class);
    if (pool->carriers_joined == NULL) {
        free_pool(env, pool);
        throw_illegal_state(env, "nativeCarriersJoined() JNI callback is missing");
        return 0;
    }

    const char *prefix = (*env)->GetStringUTFChars(env, thread_prefix, NULL);
    if (prefix == NULL) {
        free_pool(env, pool);
        return 0;
    }

    pool->threads = (pthread_t *)calloc((size_t)max_threads, sizeof(pthread_t));
    pool->args = (ores_carrier_arg *)calloc((size_t)max_threads, sizeof(ores_carrier_arg));
    if (pool->threads == NULL || pool->args == NULL) {
        (*env)->ReleaseStringUTFChars(env, thread_prefix, prefix);
        free_pool(env, pool);
        throw_illegal_state(env, "failed to allocate native carrier slots");
        return 0;
    }

    pthread_attr_t attr;
    if (pthread_attr_init(&attr) != 0) {
        (*env)->ReleaseStringUTFChars(env, thread_prefix, prefix);
        free_pool(env, pool);
        throw_illegal_state(env, "pthread_attr_init failed for native carrier");
        return 0;
    }
    if (pthread_attr_setstacksize(&attr, (size_t)stack_bytes) != 0) {
        pthread_attr_destroy(&attr);
        (*env)->ReleaseStringUTFChars(env, thread_prefix, prefix);
        free_pool(env, pool);
        throw_illegal_state(env, "failed to configure native carrier stack size");
        return 0;
    }

    int created = 0;
    for (int i = 0; i < max_threads; i++) {
        pool->args[i].pool = pool;
        pool->args[i].slot = i;
        pool->args[i].name = copy_thread_name(prefix, i);
        if (pool->args[i].name == NULL
                || pthread_create(&pool->threads[i], &attr, carrier_main, &pool->args[i]) != 0) {
            pthread_mutex_lock(&pool->mutex);
            pool->shutdown = 1;
            pool->started = 1;
            pthread_cond_broadcast(&pool->condition);
            pthread_mutex_unlock(&pool->mutex);
            for (int j = 0; j < created; j++) pthread_join(pool->threads[j], NULL);
            pthread_attr_destroy(&attr);
            (*env)->ReleaseStringUTFChars(env, thread_prefix, prefix);
            free_pool(env, pool);
            throw_illegal_state(env, "pthread_create failed for Oreslang carrier");
            return 0;
        }
        created++;
    }

    pthread_attr_destroy(&attr);
    (*env)->ReleaseStringUTFChars(env, thread_prefix, prefix);
    return (jlong)(intptr_t)pool;
}

JNIEXPORT void JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeStart(
        JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    ores_carrier_pool *pool = (ores_carrier_pool *)(intptr_t)handle;
    if (pool == NULL) return;

    /*
     * This is the first JNI startup barrier, preceding Java's bounded
     * carrierLoopsEntered.await(). An unbounded pthread_cond_wait here would
     * defeat Java's timeout if AttachCurrentThreadAsDaemon stalled. Use an
     * absolute CLOCK_REALTIME deadline as required by the default pthread
     * condition variable clock. A failed or timed-out attachment is retired
     * by Java's ensureStarted() finally via nativeShutdown(), never admitted.
     */
    struct timespec deadline;
    if (clock_gettime(CLOCK_REALTIME, &deadline) != 0) {
        throw_illegal_state(env, "failed to read native carrier startup clock");
        return;
    }
    deadline.tv_sec += 30;
    pthread_mutex_lock(&pool->mutex);
    pool->started = 1;
    pthread_cond_broadcast(&pool->condition);
    int wait_status = 0;
    while (!pool->shutdown && pool->attach_ready_count < pool->max_threads) {
        int rc = pthread_cond_timedwait(&pool->condition, &pool->mutex, &deadline);
        if (rc != 0) {
            wait_status = rc;
            break;
        }
    }
    int failures = pool->attach_failures;
    int attached = pool->attach_ready_count;
    int stopped = pool->shutdown;
    pthread_mutex_unlock(&pool->mutex);
    if (wait_status == ETIMEDOUT) {
        throw_illegal_state(env, "native carrier JNI attachment timed out");
    } else if (wait_status != 0) {
        throw_illegal_state(env, "native carrier JNI attachment wait failed");
    } else if (stopped || attached != pool->max_threads || failures != 0) {
        throw_illegal_state(env, "native carrier pthread attachment incomplete or failed");
    }
}

JNIEXPORT void JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeSetDesired(
        JNIEnv *env, jclass cls, jlong handle, jint desired_threads) {
    (void)cls;
    ores_carrier_pool *pool = (ores_carrier_pool *)(intptr_t)handle;
    if (pool == NULL) return;
    if (desired_threads <= 0 || desired_threads > pool->max_threads) {
        throw_illegal_state(env, "native desired carrier count is out of bounds");
        return;
    }
    pthread_mutex_lock(&pool->mutex);
    pool->desired_threads = (int)desired_threads;
    pthread_cond_broadcast(&pool->condition);
    pthread_mutex_unlock(&pool->mutex);
}

JNIEXPORT void JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeAwaitEnabled(
        JNIEnv *env, jclass cls, jlong handle, jint slot) {
    (void)env;
    (void)cls;
    ores_carrier_pool *pool = (ores_carrier_pool *)(intptr_t)handle;
    if (pool == NULL) return;
    pthread_mutex_lock(&pool->mutex);
    while (!pool->shutdown && slot >= pool->desired_threads) {
        pthread_cond_wait(&pool->condition, &pool->mutex);
    }
    pthread_mutex_unlock(&pool->mutex);
}

static void *carrier_reaper_main(void *raw) {
    ores_carrier_pool *pool = (ores_carrier_pool *)raw;

    // Joining happens off the runtime/control-plane caller. A carrier that is
    // still inside non-cooperative guest code may delay reclamation of this
    // retired pool, but can no longer block ActorRuntime.close()/shutdownNow().
    for (int i = 0; i < pool->max_threads; i++) {
        pthread_join(pool->threads[i], NULL);
    }

    JNIEnv *env = NULL;
    JavaVM *jvm = pool->jvm;
    JavaVMAttachArgs attach;
    memset(&attach, 0, sizeof(attach));
    attach.version = JNI_VERSION_1_8;
    attach.name = "ores-carrier-reaper";
    attach.group = NULL;

    jint status = (*jvm)->AttachCurrentThreadAsDaemon(
            jvm, (void **)&env, &attach);
    if (status == JNI_OK && env != NULL) {
        /* All actor pthreads have been joined above. The executor may now
         * report physical retirement, but not before this callback. Keep its
         * JNI global reference rooted until the notification has returned. */
        (*env)->CallVoidMethod(env, pool->executor, pool->carriers_joined);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
        free_pool(env, pool);
        (*jvm)->DetachCurrentThread(jvm);
    }
    // If the VM is already tearing down and attachment fails, deliberately
    // leak only the retired native pool metadata rather than touching JNI with
    // an invalid environment. Process teardown will reclaim it.
    return NULL;
}

JNIEXPORT void JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeShutdown(
        JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    ores_carrier_pool *pool = (ores_carrier_pool *)(intptr_t)handle;
    if (pool == NULL) return;

    pthread_mutex_lock(&pool->mutex);
    if (!pool->shutdown) {
        pool->shutdown = 1;
        pool->started = 1;
        pthread_cond_broadcast(&pool->condition);
    }
    pthread_mutex_unlock(&pool->mutex);

    pthread_t reaper;
    if (pthread_create(&reaper, NULL, carrier_reaper_main, pool) == 0) {
        pthread_detach(reaper);
        return;
    }

    /*
     * Resource exhaustion must not force the caller back into unbounded joins.
     * Leave this retired pool rooted until process teardown. Actor admission is
     * already closed and every parked/cooperative carrier has been woken.
     */
}

JNIEXPORT jlong JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCurrentThreadId(
        JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jlong)(uintptr_t)pthread_self();
}

JNIEXPORT jlong JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCurrentOsThreadId(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
#if defined(__APPLE__)
    uint64_t id = 0;
    return pthread_threadid_np(NULL, &id) == 0 ? (jlong)id : 0;
#elif defined(__linux__)
    long id = syscall(SYS_gettid);
    return id > 0 ? (jlong)id : 0;
#else
    return 0;
#endif
}

/* Receipt-only observation: no interrupt or signal delivery. A detached reaper
 * is physically gone only when its actual kernel identity is absent. */
JNIEXPORT jint JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeOsThreadAlive(
        JNIEnv *env, jclass cls, jlong id) {
    (void)env;
    (void)cls;
    if (id <= 0) return -1;
#if defined(__APPLE__)
    thread_act_array_t threads = NULL;
    mach_msg_type_number_t count = 0;
    if (task_threads(mach_task_self(), &threads, &count) != KERN_SUCCESS) return -1;
    jint answer = 0;
    for (mach_msg_type_number_t i = 0; i < count; i++) {
        thread_identifier_info_data_t info;
        mach_msg_type_number_t size = THREAD_IDENTIFIER_INFO_COUNT;
        kern_return_t status = thread_info(threads[i], THREAD_IDENTIFIER_INFO, (thread_info_t)&info, &size);
        if (status == KERN_SUCCESS && info.thread_id == (uint64_t)id) answer = 1;
        else if (status != KERN_SUCCESS && answer == 0) answer = -1;
        mach_port_deallocate(mach_task_self(), threads[i]);
    }
    vm_deallocate(mach_task_self(), (vm_address_t)threads, count * sizeof(thread_t));
    return answer;
#elif defined(__linux__)
    if (syscall(SYS_tgkill, getpid(), (pid_t)id, 0) == 0) return 1;
    return errno == ESRCH ? 0 : -1;
#else
    return -1;
#endif
}

JNIEXPORT jlong JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCurrentThreadCpuNanos(
        JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jlong)pthread_cpu_time_nanos(pthread_self());
}

JNIEXPORT jlong JNICALL
Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCarrierCpuTimeNanos(
        JNIEnv *env, jclass cls, jlong handle, jint slot) {
    (void)env;
    (void)cls;
    ores_carrier_pool *pool = (ores_carrier_pool *)(intptr_t)handle;
    if (pool == NULL || slot < 0 || slot >= pool->max_threads) return 0;
    return (jlong)pthread_cpu_time_nanos(pool->threads[slot]);
}

static uint64_t pthread_cpu_time_nanos(pthread_t pthread) {
#if defined(__APPLE__)
    mach_port_t mach_thread = pthread_mach_thread_np(pthread);
    thread_basic_info_data_t info;
    mach_msg_type_number_t count = THREAD_BASIC_INFO_COUNT;
    kern_return_t status = thread_info(
            mach_thread,
            THREAD_BASIC_INFO,
            (thread_info_t)&info,
            &count);
    if (status != KERN_SUCCESS) return 0;
    uint64_t user = (uint64_t)info.user_time.seconds * 1000000000ULL
            + (uint64_t)info.user_time.microseconds * 1000ULL;
    uint64_t system = (uint64_t)info.system_time.seconds * 1000000000ULL
            + (uint64_t)info.system_time.microseconds * 1000ULL;
    return user + system;
#elif defined(CLOCK_THREAD_CPUTIME_ID)
    clockid_t clock_id;
    if (pthread_getcpuclockid(pthread, &clock_id) != 0) return 0;
    struct timespec ts;
    if (clock_gettime(clock_id, &ts) != 0) return 0;
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
#else
    (void)pthread;
    return 0;
#endif
}

/* Validate against the caller's allowed CPUs before creating any actor workers. */
JNIEXPORT jint JNICALL Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCpuAffinity(
        JNIEnv *env, jclass cls, jint cpu, jboolean bind) {
    (void)env; (void)cls;
#if defined(__linux__)
    if (cpu < 0 || cpu >= CPU_SETSIZE) return EINVAL;
    cpu_set_t allowed;
    if (sched_getaffinity(0, sizeof allowed, &allowed) != 0) return errno;
    if (!bind) return CPU_ISSET(cpu, &allowed) ? 0 : EINVAL;
    cpu_set_t selected; CPU_ZERO(&selected); CPU_SET(cpu, &selected);
    /* The complete current mask is already the requested singleton. Unlike
     * sched_getcpu(), this observation cannot mistake a wider allowed mask for
     * strict affinity. No cached evidence survives an external mask change. */
    if (CPU_EQUAL(&allowed, &selected)) return 0;
    return sched_setaffinity(0, sizeof selected, &selected) == 0 ? 0 : errno;
#else
    (void)cpu; (void)bind;
    return ENOTSUP;
#endif
}

JNIEXPORT jint JNICALL Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCurrentCpu(
        JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
#if defined(__linux__)
    return sched_getcpu();
#else
    return -1;
#endif
}
