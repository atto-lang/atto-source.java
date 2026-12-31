/* Linux host C test: production JNI entrypoints, test JNI table, real libc.
 * Link --wrap=posix_memalign,--wrap=free; never pass stale buffers to JNI. */
#define _POSIX_C_SOURCE 200112L
#include <jni.h>
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

JNIEXPORT jobject JNICALL Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(JNIEnv *, jclass, jint);
JNIEXPORT void JNICALL Java_dev_oreslang_runtime_ActorNativeArena_releaseNative(JNIEnv *, jclass, jobject);
int __real_posix_memalign(void **, size_t, size_t);
void __real_free(void *);

struct slot { void *address; size_t size; int published; };
static struct slot slots[4];
static unsigned attempts, allocations, frees, publications, checked_bytes;
static int fail_alloc, fail_publish;

static struct slot *find(void *address) {
    for (size_t i=0; i<4; ++i) if (slots[i].address == address) return &slots[i];
    assert(0 && "untracked address");
    return NULL;
}
int __wrap_posix_memalign(void **p, size_t alignment, size_t size) {
    ++attempts;
    if (fail_alloc) return ENOMEM;
    int rc = __real_posix_memalign(p, alignment, size);
    assert(rc == 0 && *p != NULL);
    assert(((uintptr_t)*p % 16) == 0);
    struct slot *s = find(NULL);
    *s = (struct slot){*p, size, 0};
    memset(*p, 0xa5, size); /* Force actual initialization by production code. */
    ++allocations;
    return rc;
}
void __wrap_free(void *p) {
    assert(p != NULL);
    struct slot *s = find(p);
    for (size_t i=0; i<s->size; ++i) assert(((unsigned char *)p)[i] == 0);
    checked_bytes += (unsigned)s->size;
    *s = (struct slot){0};
    ++frees;
    __real_free(p);
}
static jobject JNICALL publish(JNIEnv *env, void *p, jlong size) {
    (void)env;
    struct slot *s = find(p);
    assert(size > 0 && (size_t)size == s->size);
    for (size_t i=0; i<s->size; ++i) assert(((unsigned char *)p)[i] == 0);
    ++publications;
    if (fail_publish) return NULL;
    s->published = 1;
    return (jobject)s;
}
static void *JNICALL address(JNIEnv *env, jobject b) {
    (void)env;
    if (!b) return NULL;
    struct slot *s = (struct slot *)b;
    assert(s->published && s->address);
    return s->address;
}
static jlong JNICALL capacity(JNIEnv *env, jobject b) {
    (void)env;
    return b ? (jlong)((struct slot *)b)->size : -1;
}
static const struct JNINativeInterface_ table = {
    .NewDirectByteBuffer = publish, .GetDirectBufferAddress = address,
    .GetDirectBufferCapacity = capacity
};
int main(void) {
    JNIEnv env = &table;
    for (int i=1; i<=512; ++i) {
        assert(!Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, 0));
        assert(!Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, -1));
        fail_alloc = 1;
        assert(!Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, i));
        fail_alloc = 0;
        fail_publish = 1;
        assert(!Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, i));
        fail_publish = 0;
        jobject a = Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, i);
        jobject b = Java_dev_oreslang_runtime_ActorNativeArena_allocateNative(&env, NULL, i+1);
        assert(a && b && a != b);
        memset(address(&env,a), 0x5a, (size_t)i);
        memset(address(&env,b), 0xc3, (size_t)i+1);
        Java_dev_oreslang_runtime_ActorNativeArena_releaseNative(&env,NULL,a);
        for (int j=0; j<i+1; ++j) assert(((unsigned char *)address(&env,b))[j] == 0xc3);
        Java_dev_oreslang_runtime_ActorNativeArena_releaseNative(&env,NULL,b);
        Java_dev_oreslang_runtime_ActorNativeArena_releaseNative(&env,NULL,NULL);
        assert(allocations == frees);
        for (size_t j=0; j<4; ++j) assert(slots[j].address == NULL);
    }
    assert(attempts==2048 && allocations==1536 && frees==1536 && publications==1536);
    assert(checked_bytes == 394496);
    printf("NATIVE_ALLOCATOR_LIFECYCLE_PASS rounds=512 attempts=%u allocations=%u frees=%u publications=%u zeroedBytes=%u\n", attempts,allocations,frees,publications,checked_bytes);
    return 0;
}
