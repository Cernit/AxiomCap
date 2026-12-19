// Standalone JNI harness for verifying Phase 2 LSPlant ART hooks on Android 12 & 17 emulators.
// Built only when -DAXIOM_BUILD_ANDROID_TEST_LIB=ON (never shipped in the production AxiomCap APK).

#include <jni.h>
#include <cstring>
#include <string>
#include <vector>

#include "java_hooks.h"
#include "native_hooks.h"
#include "protocol.h"

namespace {

std::string jstr_to_std(JNIEnv* env, jstring s) {
  if (env == nullptr || s == nullptr) return "";
  const char* p = env->GetStringUTFChars(s, nullptr);
  if (p == nullptr) return "";
  std::string out(p);
  env->ReleaseStringUTFChars(s, p);
  return out;
}

std::vector<uint8_t> jbytes_to_vec(JNIEnv* env, jbyteArray arr) {
  if (env == nullptr || arr == nullptr) return {};
  jsize len = env->GetArrayLength(arr);
  if (len <= 0) return {};
  std::vector<uint8_t> out(static_cast<size_t>(len));
  env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
  return out;
}

}  // namespace

extern "C" {

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_Phase2NativeHarness_testDegradedInit(JNIEnv* env,
                                                     jclass /*cls*/,
                                                     jbyteArray ca_der) {
  axiom::RuntimePolicy pol;
  pol.package_name = "dev.netlab";
  pol.pid = 1;
  pol.uid = 10100;
  pol.generation = 1;
  pol.flags = axiom::kFlagEnableJava;
  pol.ca_der = jbytes_to_vec(env, ca_der);
  pol.companion_fd = -1;
  pol.lsplant_handle = nullptr;

  axiom::InitOutcome outcome = axiom::install_native_hooks(std::move(pol));
  axiom::install_java_hooks(env, nullptr, "dev.netlab", &outcome);
  return static_cast<jint>(outcome.java_status);
}

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_Phase2NativeHarness_initWithRealLsplant(JNIEnv* env,
                                                        jclass /*cls*/,
                                                        jstring lsplant_path,
                                                        jbyteArray ca_der) {
  std::string path = jstr_to_std(env, lsplant_path);
  void* handle = axiom::load_lsplant_from_path(path.c_str());

  axiom::RuntimePolicy pol;
  pol.package_name = "dev.netlab";
  pol.pid = 1;
  pol.uid = 10100;
  pol.generation = 1;
  pol.flags = axiom::kFlagEnableJava;  // Native hooks intentionally off so tests isolate Phase 2 Java layer!
  pol.ca_der = jbytes_to_vec(env, ca_der);
  pol.companion_fd = -1;
  pol.lsplant_handle = handle;

  axiom::InitOutcome outcome = axiom::install_native_hooks(std::move(pol));
  axiom::install_java_hooks(env, handle, "dev.netlab", &outcome);
  return static_cast<jint>(outcome.java_status);
}

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_Phase2NativeHarness_triggerStageB(JNIEnv* env,
                                                  jclass /*cls*/,
                                                  jobject app_class_loader,
                                                  jstring pkg,
                                                  jlong version_code,
                                                  jlong apk_mtime,
                                                  jobjectArray apk_paths) {
  jclass unpin_cls = axiom::get_java_unpin_class();
  if (unpin_cls == nullptr) return -1;
  jmethodID m = env->GetStaticMethodID(
      unpin_cls, "installStageB",
      "(Ljava/lang/ClassLoader;Ljava/lang/String;JJ[Ljava/lang/String;)I");
  if (m == nullptr) {
    if (env->ExceptionCheck()) env->ExceptionClear();
    return -2;
  }
  jint rc = env->CallStaticIntMethod(unpin_cls, m, app_class_loader, pkg, version_code, apk_mtime,
                                     apk_paths);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return -3;
  }
  return rc;
}

[[gnu::visibility("default")]] JNIEXPORT jint JNICALL
Java_dev_netlab_Phase2NativeHarness_triggerObfuscatedOkHttp(JNIEnv* env,
                                                            jclass /*cls*/,
                                                            jobject app_class_loader,
                                                            jstring pkg,
                                                            jlong version_code,
                                                            jlong apk_mtime,
                                                            jobjectArray apk_paths) {
  jclass unpin_cls = axiom::get_java_unpin_class();
  if (unpin_cls == nullptr) return -1;
  jmethodID m = env->GetStaticMethodID(
      unpin_cls, "installObfuscatedOkHttp",
      "(Ljava/lang/ClassLoader;Ljava/lang/String;JJ[Ljava/lang/String;)I");
  if (m == nullptr) {
    if (env->ExceptionCheck()) env->ExceptionClear();
    return -2;
  }
  jint rc = env->CallStaticIntMethod(unpin_cls, m, app_class_loader, pkg, version_code, apk_mtime,
                                     apk_paths);
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    return -3;
  }
  return rc;
}

}  // extern "C"
