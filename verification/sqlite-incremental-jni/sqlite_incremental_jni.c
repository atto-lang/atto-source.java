#include "SqliteIncrementalSnapshotV1Check.h"
#include "sqlite_scheduled_snapshot.h"
#include <stdint.h>
#include <stdio.h>
static atto_sqlite_snapshot_driver* driver(jlong value){return (atto_sqlite_snapshot_driver*)(uintptr_t)value;}
JNIEXPORT jlong JNICALL Java_SqliteIncrementalSnapshotV1Check_open(JNIEnv*env,jclass cls,jstring path){
 (void)cls;
 if(!path)return 0;
 const char*s=(*env)->GetStringUTFChars(env,path,NULL);
 if(!s)return 0;
 const atto_sqlite_snapshot_policy p={10,2,3,8,128,128*4096};
 atto_sqlite_snapshot_driver*d=NULL;
 atto_sqlite_status rc=atto_snapshot_driver_open_exclusive(s,p,0,&d);
 (*env)->ReleaseStringUTFChars(env,path,s);
 return rc==ATTO_SQLITE_OK?(jlong)(uintptr_t)d:0;
}
JNIEXPORT jint JNICALL Java_SqliteIncrementalSnapshotV1Check_put(JNIEnv*env,jclass cls,jlong d,jlong now,jint id){
 (void)env;(void)cls;
 if(now<0)return ATTO_SQLITE_INVALID;
 char key[32];int n=snprintf(key,sizeof key,"id-%d",(int)id);
 if(n<0||(size_t)n>=sizeof key)return ATTO_SQLITE_INVALID;
 uint8_t digest[32]={0};
 return atto_snapshot_driver_put(driver(d),(uint64_t)now,key,digest,key,0,"x",1).status;
}
JNIEXPORT jint JNICALL Java_SqliteIncrementalSnapshotV1Check_tick(JNIEnv*env,jclass cls,jlong d,jlong now,jint pages){
 (void)env;(void)cls;return now<0?SNAP_INVALID:atto_snapshot_driver_tick_incremental(driver(d),(uint64_t)now,1,pages);
}
JNIEXPORT jint JNICALL Java_SqliteIncrementalSnapshotV1Check_cancel(JNIEnv*env,jclass cls,jlong d,jlong now){
 (void)env;(void)cls;return now<0?SNAP_INVALID:atto_snapshot_driver_cancel_copy(driver(d),(uint64_t)now);
}
JNIEXPORT jint JNICALL Java_SqliteIncrementalSnapshotV1Check_drain(JNIEnv*env,jclass cls,jlong d,jlong now){
 (void)env;(void)cls;return now<0?ATTO_SQLITE_INVALID:atto_snapshot_driver_begin_shutdown(driver(d),(uint64_t)now);
}
JNIEXPORT jint JNICALL Java_SqliteIncrementalSnapshotV1Check_finish(JNIEnv*env,jclass cls,jlong value){
 (void)env;(void)cls;atto_sqlite_snapshot_driver*d=driver(value);return atto_snapshot_driver_finish_shutdown(&d);
}
JNIEXPORT void JNICALL Java_SqliteIncrementalSnapshotV1Check_close(JNIEnv*env,jclass cls,jlong d){
 (void)env;(void)cls;atto_snapshot_driver_close(driver(d));
}
