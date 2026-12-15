// Temporary architecture probe: can a normal (non-root) app process dlopen the vendor
// OpenCL implementation on this device, and does it expose an Adreno GPU? Uses dlopen/dlsym
// only — no link-time dependency on libOpenCL.so — so it sidesteps the vendor dependency
// chain that broke static linking in the 2026-12-06 experiment.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstring>

#define LOG_TAG "NPUAgent-OpenCLProbe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

using clGetPlatformIDs_fn   = int (*)(unsigned int, void *, unsigned int *);
using clGetPlatformInfo_fn  = int (*)(void *, unsigned int, size_t, void *, size_t *);
using clGetDeviceIDs_fn     = int (*)(void *, unsigned long, unsigned int, void *, unsigned int *);
using clGetDeviceInfo_fn    = int (*)(void *, unsigned int, size_t, void *, size_t *);

static const unsigned int CL_PLATFORM_NAME = 0x0902;
static const unsigned int CL_PLATFORM_VENDOR = 0x0903;
static const unsigned long CL_DEVICE_TYPE_GPU = 1UL << 2;
static const unsigned int CL_DEVICE_NAME = 0x102B;
static const unsigned int CL_DEVICE_VERSION = 0x102C;

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
    // Try several candidate paths: bare name (public.libraries.txt), absolute vendor paths,
    // and the Adreno ICD directly. RTLD_LAZY so unresolved vendor deps don't abort at load.
    const char *candidates[] = {
        "libOpenCL.so",
        "/vendor/lib64/libOpenCL.so",
        "/system/lib64/libOpenCL.so",
        "/vendor/lib64/libOpenCL_adreno.so",
        "/vendor/lib64/egl/libOpenCL_adreno.so",
    };
    void *h = nullptr;
    const char *used = nullptr;
    for (const char *p : candidates) {
        h = dlopen(p, RTLD_LAZY);
        if (h) { used = p; LOGI("dlopen(%s) OK", p); break; }
        LOGI("dlopen(%s) FAILED: %s", p, dlerror());
    }
    // Vulkan loader is an NDK public library, so a normal app can dlopen it.
    void *hvk = dlopen("libvulkan.so", RTLD_LAZY);
    if (hvk) {
        LOGI("dlopen(libvulkan.so) OK; vkGetInstanceProcAddr=%p",
             dlsym(hvk, "vkGetInstanceProcAddr"));
    } else {
        LOGI("dlopen(libvulkan.so) FAILED: %s", dlerror());
    }
    if (!h) {
        LOGI("PROBE_RESULT: ALL_OPENCL_FAILED (vulkan=%s)", hvk ? "OK" : "FAIL");
        return JNI_VERSION_1_6;
    }
    LOGI("using handle from %s", used);

    auto pIDs = reinterpret_cast<clGetPlatformIDs_fn>(dlsym(h, "clGetPlatformIDs"));
    auto pInfo = reinterpret_cast<clGetPlatformInfo_fn>(dlsym(h, "clGetPlatformInfo"));
    auto dIDs = reinterpret_cast<clGetDeviceIDs_fn>(dlsym(h, "clGetDeviceIDs"));
    auto dInfo = reinterpret_cast<clGetDeviceInfo_fn>(dlsym(h, "clGetDeviceInfo"));
    if (!pIDs || !pInfo || !dIDs || !dInfo) {
        LOGI("dlsym FAILED: pIDs=%d pInfo=%d dIDs=%d dInfo=%d",
             !pIDs, !pInfo, !dIDs, !dInfo);
        return JNI_VERSION_1_6;
    }

    unsigned int np = 0;
    int rc = pIDs(0, nullptr, &np);
    LOGI("clGetPlatformIDs rc=%d num_platforms=%u", rc, np);
    if (rc != 0 || np == 0) return JNI_VERSION_1_6;

    void *platform = nullptr;
    pIDs(1, &platform, nullptr);
    char buf[512] = {0};
    pInfo(platform, CL_PLATFORM_VENDOR, sizeof(buf), buf, nullptr);
    LOGI("platform vendor: %s", buf);
    memset(buf, 0, sizeof(buf));
    pInfo(platform, CL_PLATFORM_NAME, sizeof(buf), buf, nullptr);
    LOGI("platform name: %s", buf);

    unsigned int nd = 0;
    rc = dIDs(platform, CL_DEVICE_TYPE_GPU, 0, nullptr, &nd);
    LOGI("clGetDeviceIDs(GPU) rc=%d num_devices=%u", rc, nd);
    if (rc != 0 || nd == 0) return JNI_VERSION_1_6;

    void *device = nullptr;
    dIDs(platform, CL_DEVICE_TYPE_GPU, 1, &device, nullptr);
    memset(buf, 0, sizeof(buf));
    dInfo(device, CL_DEVICE_NAME, sizeof(buf), buf, nullptr);
    LOGI("GPU device: %s", buf);
    memset(buf, 0, sizeof(buf));
    dInfo(device, CL_DEVICE_VERSION, sizeof(buf), buf, nullptr);
    LOGI("GPU version: %s", buf);
    LOGI("PROBE_RESULT: OPENCL_GPU_OK");
    return JNI_VERSION_1_6;
}
