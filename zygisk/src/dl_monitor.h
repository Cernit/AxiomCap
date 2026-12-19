#pragma once

namespace axiom {

#if defined(__ANDROID__)
using DlopenNotifyCb = void (*)();

// Installs PLT hooks on dlopen / android_dlopen_ext / __loader_dlopen /
// __loader_android_dlopen_ext across loaded modules and invokes `on_new_library`
// whenever a new shared library is loaded.
void install_dl_monitor(DlopenNotifyCb on_new_library);
#endif

}  // namespace axiom
