// JNI bridge between the Android app and libadrenotools.
//
// libadrenotools lets us load a custom Vulkan driver (for example Turnip) into
// the process and returns a handle to a private copy of the system Vulkan
// loader that routes every driver lookup to that custom driver.  We only keep
// the loader's vkGetInstanceProcAddr and hand it to libmpv / libplacebo, which
// use it for every Vulkan call.  Other architectures and Android releases
// without the required linker-namespace APIs simply keep the system loader.
//
// This file is only compiled into libadrenotools_bridge.so on arm64, and that
// library is loaded lazily by AdrenoToolsBridge.kt when a custom driver is used.

#include <jni.h>
#include <dlfcn.h>
#include <vulkan/vulkan.h>

#include "log.h"

#ifdef MPV_HAS_ADRENOTOOLS
#include <adrenotools/driver.h>

extern "C" {
__attribute__((visibility("default")))
void mpv_android_set_vk_get_proc_addr(PFN_vkGetInstanceProcAddr get_proc_addr);
}
#endif

#define BRIDGE_FUNC_NAME(name) Java_is_xyz_mpv_AdrenoToolsBridge_##name
#define BRIDGE_FUNC(return_type, name, ...) \
    JNIEXPORT return_type JNICALL BRIDGE_FUNC_NAME(name)(JNIEnv *env, jobject obj, ##__VA_ARGS__)

namespace {
PFN_vkGetInstanceProcAddr g_custom_get_proc_addr = nullptr;
void *g_custom_loader_handle = nullptr;
}

extern "C" {
BRIDGE_FUNC(jboolean, setupCustomDriver, jstring j_tmp_dir, jstring j_hook_lib_dir,
            jstring j_driver_dir, jstring j_driver_name);
BRIDGE_FUNC(void, clearCustomDriver);
};

BRIDGE_FUNC(jboolean, setupCustomDriver, jstring j_tmp_dir, jstring j_hook_lib_dir,
            jstring j_driver_dir, jstring j_driver_name) {
#ifdef MPV_HAS_ADRENOTOOLS
    const char *tmp_dir = env->GetStringUTFChars(j_tmp_dir, nullptr);
    const char *hook_lib_dir = env->GetStringUTFChars(j_hook_lib_dir, nullptr);
    const char *driver_dir = env->GetStringUTFChars(j_driver_dir, nullptr);
    const char *driver_name = env->GetStringUTFChars(j_driver_name, nullptr);

    ALOGV("adrenotools: loading %s%s", driver_dir, driver_name);
    void *handle = adrenotools_open_libvulkan(
        RTLD_NOW | RTLD_GLOBAL, ADRENOTOOLS_DRIVER_CUSTOM,
        tmp_dir, hook_lib_dir, driver_dir, driver_name, nullptr, nullptr);

    PFN_vkGetInstanceProcAddr get_proc_addr = nullptr;
    if (handle)
        get_proc_addr =
            reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(handle, "vkGetInstanceProcAddr"));

    env->ReleaseStringUTFChars(j_tmp_dir, tmp_dir);
    env->ReleaseStringUTFChars(j_hook_lib_dir, hook_lib_dir);
    env->ReleaseStringUTFChars(j_driver_dir, driver_dir);
    env->ReleaseStringUTFChars(j_driver_name, driver_name);

    if (!handle) {
        ALOGE("adrenotools: failed to open custom Vulkan driver");
        return JNI_FALSE;
    }
    if (!get_proc_addr) {
        ALOGE("adrenotools: custom loader has no vkGetInstanceProcAddr");
        return JNI_FALSE;
    }

    g_custom_loader_handle = handle;
    g_custom_get_proc_addr = get_proc_addr;
    mpv_android_set_vk_get_proc_addr(get_proc_addr);
    ALOGV("adrenotools: custom Vulkan driver active (loader %p)", g_custom_loader_handle);
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

BRIDGE_FUNC(void, clearCustomDriver) {
#ifdef MPV_HAS_ADRENOTOOLS
    g_custom_get_proc_addr = nullptr;
    mpv_android_set_vk_get_proc_addr(nullptr);
#endif
    // The loader handle is intentionally kept loaded; unloading a Vulkan
    // loader after use is not safe and the process is short-lived anyway.
    (void) g_custom_loader_handle;
}
