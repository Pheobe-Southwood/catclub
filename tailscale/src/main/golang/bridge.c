#include "bridge.h"

#ifdef __ANDROID__
#include <android/log.h>
#else
#include <stdio.h>
#endif
#include <stdatomic.h>

#define TS_LOG_TAG "CatClubTailscale"

static _Atomic uintptr_t g_protect_fn = 0;
static _Atomic uintptr_t g_bind_fn = 0;
static _Atomic uintptr_t g_event_fn = 0;
static _Atomic uintptr_t g_ifaces_fn = 0;

void catts_set_callbacks(uintptr_t protect_fn, uintptr_t bind_fn, uintptr_t event_fn, uintptr_t ifaces_fn) {
    atomic_store(&g_protect_fn, protect_fn);
    atomic_store(&g_bind_fn, bind_fn);
    atomic_store(&g_event_fn, event_fn);
    atomic_store(&g_ifaces_fn, ifaces_fn);
}

int catts_protect_socket(int fd) {
    catts_protect_fn fn = (catts_protect_fn)atomic_load(&g_protect_fn);
    if (fn == NULL) {
        return 1;
    }
    return fn(fd);
}

int catts_bind_socket(int fd) {
    catts_bind_fn fn = (catts_bind_fn)atomic_load(&g_bind_fn);
    if (fn == NULL) {
        return 1;
    }
    return fn(fd);
}

void catts_emit_event(char *json_str) {
    catts_event_fn fn = (catts_event_fn)atomic_load(&g_event_fn);
    if (fn != NULL && json_str != NULL) {
        fn(json_str);
    }
    free(json_str);
}

char *catts_get_interfaces(void) {
    catts_get_interfaces_fn fn = (catts_get_interfaces_fn)atomic_load(&g_ifaces_fn);
    if (fn == NULL) {
        return NULL;
    }
    return fn();
}

void catts_log_info(char *msg) {
    if (msg != NULL) {
#ifdef __ANDROID__
        __android_log_write(ANDROID_LOG_INFO, TS_LOG_TAG, msg);
#else
        fprintf(stderr, "[I/%s] %s\n", TS_LOG_TAG, msg);
#endif
        free(msg);
    }
}

void catts_log_warn(char *msg) {
    if (msg != NULL) {
#ifdef __ANDROID__
        __android_log_write(ANDROID_LOG_WARN, TS_LOG_TAG, msg);
#else
        fprintf(stderr, "[W/%s] %s\n", TS_LOG_TAG, msg);
#endif
        free(msg);
    }
}

void catts_log_error(char *msg) {
    if (msg != NULL) {
#ifdef __ANDROID__
        __android_log_write(ANDROID_LOG_ERROR, TS_LOG_TAG, msg);
#else
        fprintf(stderr, "[E/%s] %s\n", TS_LOG_TAG, msg);
#endif
        free(msg);
    }
}
