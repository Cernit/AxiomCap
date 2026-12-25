#include <jni.h>
#include <stdlib.h>
#include <string.h>

static JavaVM *vm;
static jclass bridge;
static jmethodID owner;
static jmethodID ready, changed;
static jmethodID signCertificate, signRemote, exportFile;
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *jvm, void *reserved) {
    JNIEnv *env;
    if ((*jvm)->GetEnv(jvm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    vm = jvm;
    jclass cls = (*env)->FindClass(env, "dev/axiomcap/Bridge");
    if (!cls) return JNI_ERR;
    bridge = (*env)->NewGlobalRef(env, cls);
    owner = (*env)->GetStaticMethodID(env, cls, "owner", "(ILjava/lang/String;ILjava/lang/String;I)Ljava/lang/String;");
    signCertificate = (*env)->GetStaticMethodID(env, cls, "signCertificate", "([B[B)[B");
    ready = (*env)->GetStaticMethodID(env, cls, "controlReady", "()V");
    changed = (*env)->GetStaticMethodID(env, cls, "remoteChanged", "()V");
    signRemote = (*env)->GetStaticMethodID(env, cls, "signRemote", "([B[B)[B");
    exportFile = (*env)->GetStaticMethodID(env, cls, "openExport", "(Ljava/lang/String;)I");
    return owner && signCertificate && ready && changed && signRemote && exportFile ? JNI_VERSION_1_6 : JNI_ERR;
}

// No request data crosses this callback. Android dequeues through JNI.
static void signalHost(jmethodID method) {
    JNIEnv *env;
    int attach = (*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK;
    if (attach && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return;
    (*env)->CallStaticVoidMethod(env, bridge, method);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (attach) (*vm)->DetachCurrentThread(vm);
}
void controlReady(void) { signalHost(ready); }
void remoteChanged(void) { signalHost(changed); }

// Only the operation ID crosses the bridge. Android owns the picker URI
// and transfers one descriptor to Go after the source has been verified.
int openExport(const char *operation) {
    JNIEnv *env;
    int attach = (*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK;
    if (attach && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return -1;
    int fd = -1;
    jstring id = (*env)->NewStringUTF(env, operation);
    if (id) {
        fd = (*env)->CallStaticIntMethod(env, bridge, exportFile, id);
        (*env)->DeleteLocalRef(env, id);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        fd = -1;
    }
    if (attach) (*vm)->DetachCurrentThread(vm);
    return fd;
}

// Called on both the exporting Java thread and Go's TLS handshake threads.
int signDigest(int remote, const void *keyHash, const void *digest, void *out, int capacity) {
    JNIEnv *env;
    int attach = (*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK;
    if (attach && (*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return 0;
    int size = 0;
    jbyteArray keyArg = (*env)->NewByteArray(env, 32);
    jbyteArray digestArg = keyArg ? (*env)->NewByteArray(env, 32) : NULL;
    if (keyArg && digestArg) {
        (*env)->SetByteArrayRegion(env, keyArg, 0, 32, keyHash);
        (*env)->SetByteArrayRegion(env, digestArg, 0, 32, digest);
        jbyteArray result = (*env)->CallStaticObjectMethod(env, bridge, remote ? signRemote : signCertificate, keyArg, digestArg);
        if (!(*env)->ExceptionCheck(env) && result) {
            int n = (*env)->GetArrayLength(env, result);
            if (n > 0 && n <= capacity) {
                (*env)->GetByteArrayRegion(env, result, 0, n, out);
                size = n;
            }
            (*env)->DeleteLocalRef(env, result);
        }
    }
    if (digestArg) (*env)->DeleteLocalRef(env, digestArg);
    if (keyArg) (*env)->DeleteLocalRef(env, keyArg);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        size = 0;
    }
    if (attach) (*vm)->DetachCurrentThread(vm);
    return size;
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
