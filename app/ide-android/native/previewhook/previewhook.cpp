// JNI glue for dev.ide.preview.realview.hook.ArtHooks: LSPlant initialised with Dobby as its inline hooker and xDL
// as its libart symbol resolver (the same wiring as LSPlant's own test app). Natives are registered by name in
// JNI_OnLoad, so the Kotlin class only has to keep its name (proguard-rules.pro).
#include <android/log.h>
#include <dobby.h>
#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>

#include <string>
#include <string_view>

#include "lsplant.hpp"
#include "xdl.h"

#define LOG_TAG "PreviewHook"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

uintptr_t PageSize() { return static_cast<uintptr_t>(sysconf(_SC_PAGESIZE)); }

void *InlineHooker(void *target, void *hooker) {
    uintptr_t page = PageSize();
    auto start = reinterpret_cast<uintptr_t>(target) & ~(page - 1);
    ::mprotect(reinterpret_cast<void *>(start), page * 2, PROT_READ | PROT_WRITE | PROT_EXEC);
    void *origin = nullptr;
    return DobbyHook(target, hooker, &origin) == RS_SUCCESS ? origin : nullptr;
}

bool InlineUnhooker(void *func) { return DobbyDestroy(func) == RT_SUCCESS; }

bool g_tried = false;
bool g_ok = false;

jboolean Init(JNIEnv *env, jclass) {
    if (g_tried) return g_ok;
    g_tried = true;
    void *art = xdl_open("libart.so", XDL_DEFAULT);
    if (art == nullptr) {
        LOGW("xdl_open(libart.so) failed");
        return false;
    }
    // libart stays open for the life of the process: LSPlant resolves symbols lazily.
    lsplant::InitInfo info{
        .inline_hooker = InlineHooker,
        .inline_unhooker = InlineUnhooker,
        .art_symbol_resolver =
            [art](std::string_view symbol) -> void * {
                std::string s(symbol);
                void *p = xdl_sym(art, s.c_str(), nullptr);
                return p != nullptr ? p : xdl_dsym(art, s.c_str(), nullptr);
            },
        .art_symbol_prefix_resolver =
            [art](std::string_view symbol) -> void * {
                std::string s(symbol);
                void *p = xdl_sym(art, s.c_str(), nullptr);
                return p != nullptr ? p : xdl_dsym_prefix(art, s.c_str(), nullptr);
            },
    };
    g_ok = lsplant::Init(env, info);
    if (!g_ok) LOGW("lsplant::Init failed");
    return g_ok;
}

jobject Hook(JNIEnv *env, jclass, jobject target, jobject hooker, jobject callback) {
    if (!g_ok) return nullptr;
    return lsplant::Hook(env, target, hooker, callback);
}

jboolean Unhook(JNIEnv *env, jclass, jobject target) { return g_ok && lsplant::UnHook(env, target); }

jboolean IsHooked(JNIEnv *env, jclass, jobject target) { return g_ok && lsplant::IsHooked(env, target); }

jboolean Deoptimize(JNIEnv *env, jclass, jobject method) { return g_ok && lsplant::Deoptimize(env, method); }

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = env->FindClass("dev/ide/preview/realview/hook/ArtHooks");
    if (cls == nullptr) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeInit", "()Z", reinterpret_cast<void *>(Init)},
        {"nativeHook",
         "(Ljava/lang/reflect/Member;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;",
         reinterpret_cast<void *>(Hook)},
        {"nativeUnhook", "(Ljava/lang/reflect/Member;)Z", reinterpret_cast<void *>(Unhook)},
        {"nativeIsHooked", "(Ljava/lang/reflect/Member;)Z", reinterpret_cast<void *>(IsHooked)},
        {"nativeDeoptimize", "(Ljava/lang/reflect/Member;)Z", reinterpret_cast<void *>(Deoptimize)},
    };
    if (env->RegisterNatives(cls, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
