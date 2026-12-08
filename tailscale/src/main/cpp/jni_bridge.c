#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "libcatts.h"

static JavaVM *g_jvm = NULL;
static jclass g_native_cls = NULL;
static jclass g_string_cls = NULL;
static jmethodID g_str_init_bytes = NULL;
static jmethodID g_str_get_bytes = NULL;
static jmethodID g_on_protect_socket = NULL;
static jmethodID g_on_bind_socket = NULL;
static jmethodID g_on_native_event = NULL;
static jmethodID g_on_get_interfaces = NULL;

static JNIEnv *attach_env(int *should_detach) {
    *should_detach = 0;
    if (g_jvm == NULL) {
        return NULL;
    }
    JNIEnv *env = NULL;
    jint res = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
    if (res == JNI_OK) {
        return env;
    }
    if (res == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
            *should_detach = 1;
            return env;
        }
    }
    return NULL;
}

static void detach_env(int should_detach) {
    if (should_detach && g_jvm != NULL) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
}

static void clear_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static char *jni_to_utf8(JNIEnv *env, jstring jstr) {
    if (jstr == NULL) {
        return NULL;
    }
    jbyteArray bytes = (jbyteArray)(*env)->CallObjectMethod(env, jstr, g_str_get_bytes);
    if ((*env)->ExceptionCheck(env) || bytes == NULL) {
        clear_exception(env);
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, bytes);
    char *out = (char *)malloc((size_t)len + 1);
    if (out != NULL) {
        if (len > 0) {
            (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)out);
        }
        out[len] = '\0';
    }
    (*env)->DeleteLocalRef(env, bytes);
    return out;
}

static jstring utf8_to_jni(JNIEnv *env, const char *str) {
    if (str == NULL) {
        return NULL;
    }
    size_t len = strlen(str);
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
    if (bytes == NULL) {
        return NULL;
    }
    if (len > 0) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)str);
    }
    jstring jstr = (jstring)(*env)->NewObject(env, g_string_cls, g_str_init_bytes, bytes);
    (*env)->DeleteLocalRef(env, bytes);
    return jstr;
}

static int protect_socket_cb(int fd) {
    int detach = 0;
    JNIEnv *env = attach_env(&detach);
    if (env == NULL || g_native_cls == NULL || g_on_protect_socket == NULL) {
        return 0;
    }
    jboolean ok = (*env)->CallStaticBooleanMethod(env, g_native_cls, g_on_protect_socket, (jint)fd);
    clear_exception(env);
    detach_env(detach);
    return ok ? 1 : 0;
}

static int bind_socket_cb(int fd) {
    int detach = 0;
    JNIEnv *env = attach_env(&detach);
    if (env == NULL || g_native_cls == NULL || g_on_bind_socket == NULL) {
        return 1;
    }
    jboolean ok = (*env)->CallStaticBooleanMethod(env, g_native_cls, g_on_bind_socket, (jint)fd);
    clear_exception(env);
    detach_env(detach);
    return ok ? 1 : 0;
}

static void native_event_cb(const char *json_str) {
    if (json_str == NULL) {
        return;
    }
    int detach = 0;
    JNIEnv *env = attach_env(&detach);
    if (env == NULL || g_native_cls == NULL || g_on_native_event == NULL) {
        return;
    }
    jstring jstr = utf8_to_jni(env, json_str);
    if (jstr != NULL) {
        (*env)->CallStaticVoidMethod(env, g_native_cls, g_on_native_event, jstr);
        (*env)->DeleteLocalRef(env, jstr);
    }
    clear_exception(env);
    detach_env(detach);
}

static char *get_interfaces_cb(void) {
    int detach = 0;
    JNIEnv *env = attach_env(&detach);
    if (env == NULL || g_native_cls == NULL || g_on_get_interfaces == NULL) {
        return NULL;
    }
    jstring jstr = (jstring)(*env)->CallStaticObjectMethod(env, g_native_cls, g_on_get_interfaces);
    char *out = NULL;
    if (!(*env)->ExceptionCheck(env) && jstr != NULL) {
        out = jni_to_utf8(env, jstr);
    }
    if (jstr != NULL) {
        (*env)->DeleteLocalRef(env, jstr);
    }
    clear_exception(env);
    detach_env(detach);
    return out;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;

    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    jclass local_str = (*env)->FindClass(env, "java/lang/String");
    if (local_str == NULL) return JNI_ERR;
    g_string_cls = (jclass)(*env)->NewGlobalRef(env, local_str);
    (*env)->DeleteLocalRef(env, local_str);
    g_str_init_bytes = (*env)->GetMethodID(env, g_string_cls, "<init>", "([B)V");
    g_str_get_bytes = (*env)->GetMethodID(env, g_string_cls, "getBytes", "()[B");

    jclass local_native = (*env)->FindClass(env, "com/catclub/tailscale/TailscaleNative");
    if (local_native == NULL) return JNI_ERR;
    g_native_cls = (jclass)(*env)->NewGlobalRef(env, local_native);
    (*env)->DeleteLocalRef(env, local_native);

    g_on_protect_socket = (*env)->GetStaticMethodID(env, g_native_cls, "onProtectSocket", "(I)Z");
    g_on_bind_socket = (*env)->GetStaticMethodID(env, g_native_cls, "onBindSocket", "(I)Z");
    g_on_native_event = (*env)->GetStaticMethodID(env, g_native_cls, "onNativeEvent", "(Ljava/lang/String;)V");
    g_on_get_interfaces = (*env)->GetStaticMethodID(env, g_native_cls, "onGetInterfaces", "()Ljava/lang/String;");

    if (g_str_init_bytes == NULL || g_str_get_bytes == NULL ||
        g_on_protect_socket == NULL || g_on_bind_socket == NULL ||
        g_on_native_event == NULL || g_on_get_interfaces == NULL) {
        return JNI_ERR;
    }

    tsRegisterCallbacks(
        (uintptr_t)&protect_socket_cb,
        (uintptr_t)&bind_socket_cb,
        (uintptr_t)&native_event_cb,
        (uintptr_t)&get_interfaces_cb
    );

    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeStart(JNIEnv *env, jobject thiz, jstring params_json) {
    (void)thiz;
    char *c_params = jni_to_utf8(env, params_json);
    char *res = tsStart(c_params);
    free(c_params);
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT void JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeStop(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    tsStop();
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeApplyConfig(JNIEnv *env, jobject thiz, jstring params_json) {
    (void)thiz;
    char *c_params = jni_to_utf8(env, params_json);
    char *res = tsApplyConfig(c_params);
    free(c_params);
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeStartLoginInteractive(JNIEnv *env, jobject thiz) {
    (void)thiz;
    char *res = tsStartLoginInteractive();
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeLoginWithAuthKey(JNIEnv *env, jobject thiz, jstring auth_key, jstring control_url) {
    (void)thiz;
    char *c_key = jni_to_utf8(env, auth_key);
    char *c_url = jni_to_utf8(env, control_url);
    char *res = tsLoginWithAuthKey(c_key, c_url);
    free(c_key);
    free(c_url);
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeLogout(JNIEnv *env, jobject thiz) {
    (void)thiz;
    char *res = tsLogout();
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeGetStatus(JNIEnv *env, jobject thiz, jboolean include_peers) {
    (void)thiz;
    char *res = tsGetStatus(include_peers ? 1 : 0);
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}

JNIEXPORT void JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeUpdateNetwork(
    JNIEnv *env, jobject thiz, jstring ifname, jstring gateway, jstring dns_csv, jboolean network_changed
) {
    (void)thiz;
    char *c_ifn = jni_to_utf8(env, ifname);
    char *c_gw = jni_to_utf8(env, gateway);
    char *c_dns = jni_to_utf8(env, dns_csv);
    tsUpdateNetwork(c_ifn, c_gw, c_dns, network_changed ? 1 : 0);
    free(c_ifn);
    free(c_gw);
    free(c_dns);
}

JNIEXPORT void JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeRebind(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    tsRebind();
}

JNIEXPORT void JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeFreeMemory(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    tsFreeMemory();
}

JNIEXPORT jstring JNICALL
Java_com_catclub_tailscale_TailscaleNative_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)thiz;
    char *res = tsVersion();
    jstring jres = utf8_to_jni(env, res);
    if (res != NULL) tsFreeString(res);
    return jres;
}
