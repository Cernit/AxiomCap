#include <jni.h>
#include <stdlib.h>
#include <string.h>

static JavaVM *vm;
static jclass bridge;
static jmethodID owner;
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *jvm, void *reserved) {
    JNIEnv *env;
    if ((*jvm)->GetEnv(jvm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    vm = jvm;
    jclass cls = (*env)->FindClass(env, "dev/axiomcap/Bridge");
    if (!cls) return JNI_ERR;
    bridge = (*env)->NewGlobalRef(env, cls);
    owner = (*env)->GetStaticMethodID(env, cls, "owner", "(ILjava/lang/String;ILjava/lang/String;I)Ljava/lang/String;");
    return owner ? JNI_VERSION_1_6 : JNI_ERR;
}
char *lookup(int proto, char *src, int sport, char *dst, int dport) {
    JNIEnv *env;
    int attach = (*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK;
    if (attach && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
    jstring a = (*env)->NewStringUTF(env, src), b = (*env)->NewStringUTF(env, dst);
    jstring name = (*env)->CallStaticObjectMethod(env, bridge, owner, proto, a, sport, b, dport);
    char *out = NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    else if (name) {
        const char *value = (*env)->GetStringUTFChars(env, name, NULL);
        if (value) {
            out = strdup(value);
            (*env)->ReleaseStringUTFChars(env, name, value);
        }
        (*env)->DeleteLocalRef(env, name);
    }
    (*env)->DeleteLocalRef(env, a);
    (*env)->DeleteLocalRef(env, b);
    if (attach) (*vm)->DetachCurrentThread(vm);
    return out;
}
extern void *dispatch(void *, int, int *);
JNIEXPORT jbyteArray JNICALL Java_dev_axiomcap_Bridge_call(JNIEnv *env, jobject obj, jbyteArray data) {
    int n = (*env)->GetArrayLength(env, data), length = 0;
    jbyte *p = (*env)->GetByteArrayElements(env, data, NULL);
    void *result = dispatch(p, n, &length);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
    jbyteArray bytes = (*env)->NewByteArray(env, length);
    if (bytes && length) (*env)->SetByteArrayRegion(env, bytes, 0, length, result);
    free(result);
    return bytes;
}
