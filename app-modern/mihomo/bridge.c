#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "_cgo_export.h"

JNIEXPORT jbyteArray JNICALL Java_com_coveplayer_client_EmbeddedProxy_invokeNative(JNIEnv *env, jobject self, jbyteArray input) {
    jsize n = (*env)->GetArrayLength(env, input);
    jbyte *bytes = (*env)->GetByteArrayElements(env, input, NULL);
    if (!bytes) return NULL;
    char *out = Invoke(bytes, n);
    (*env)->ReleaseByteArrayElements(env, input, bytes, JNI_ABORT);
    jsize size = (jsize)strlen(out);
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, size, (jbyte *)out);
    free(out);
    return result;
}
