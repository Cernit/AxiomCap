#pragma once

namespace axiom {

#if defined(__ANDROID__)
using DlopenNotifyCb = void (*)();
using DlcloseNotifyCb = void (*)();

// Installs PLT hooks on dlopen / android_dlopen_ext / __loader_dlopen /
// __loader_android_dlopen_ext / dlclose across loaded modules, invoking `on_new_library`
// when a new shared library is loaded and `on_close_library` when one is unloaded.
void install_dl_monitor(DlopenNotifyCb on_new_library, DlcloseNotifyCb on_close_library = nullptr);
#endif

}  // namespace axiom
