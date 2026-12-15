#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>

extern jint Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCpuAffinity(JNIEnv *, jclass, jint, jboolean);
static cpu_set_t mask;
static int gets, sets, get_error, set_error;
static void check(int ok) { if (!ok) abort(); }
int __wrap_sched_getaffinity(pid_t pid, size_t len, cpu_set_t *out) {
    check(pid == 0 && len == sizeof mask); ++gets;
    if (get_error) { errno = get_error; return -1; }
    *out = mask; return 0;
}
int __wrap_sched_setaffinity(pid_t pid, size_t len, const cpu_set_t *in) {
    check(pid == 0 && len == sizeof mask); ++sets;
    if (set_error) { errno = set_error; return -1; }
    mask = *in; return 0;
}
static jint request(int cpu, jboolean bind) {
    return Java_dev_oreslang_runtime_NativeCarrierExecutor_nativeCpuAffinity(NULL, NULL, cpu, bind);
}
int main(void) {
    unsigned cases = 0;
    for (unsigned bits = 0; bits < 256; ++bits) {
        for (int cpu = 0; cpu < 8; ++cpu) {
            CPU_ZERO(&mask);
            for (int i = 0; i < 8; ++i) if (bits & (1u << i)) CPU_SET(i, &mask);
            gets = sets = 0;
            check(request(cpu, JNI_FALSE) == ((bits & (1u << cpu)) ? 0 : EINVAL));
            check(gets == 1 && sets == 0);
            check(request(cpu, JNI_TRUE) == 0);
            check(gets == 2 && sets == (bits == (1u << cpu) ? 0 : 1));
            check(CPU_COUNT(&mask) == 1 && CPU_ISSET(cpu, &mask));
            int old_sets = sets;
            for (int i = 0; i < 3; ++i) check(request(cpu, JNI_TRUE) == 0);
            check(gets == 5 && sets == old_sets);
            ++cases;
        }
    }
    gets = sets = 0;
    check(request(-1, JNI_TRUE) == EINVAL && request(CPU_SETSIZE, JNI_TRUE) == EINVAL);
    check(gets == 0 && sets == 0);
    get_error = EIO;
    check(request(0, JNI_TRUE) == EIO && gets == 1 && sets == 0);
    get_error = 0;
    CPU_ZERO(&mask); CPU_SET(0, &mask); CPU_SET(1, &mask);
    set_error = EPERM;
    check(request(0, JNI_TRUE) == EPERM && sets == 1 && CPU_COUNT(&mask) == 2);
    set_error = 0;
    check(request(0, JNI_TRUE) == 0 && sets == 2 && CPU_COUNT(&mask) == 1);
    printf("AFFINITY_MASK_PASS mask_cpu_cases=%u error_controls=3\n", cases);
    return 0;
}
