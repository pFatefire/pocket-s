#include <jni.h>

/*
 * Store fence for the shared-memory fake gamepad rings (FakeInputWriter).
 * The Java side publishes the ring sequence around a frame; on ARM the plain
 * ByteBuffer stores are not ordered without an explicit barrier.
 */
JNIEXPORT void JNICALL
Java_com_fatefire_pockets_FakeInputWriter_nativeStoreFence(JNIEnv *env, jclass type) {
    (void) env;
    (void) type;
    __sync_synchronize();
}
