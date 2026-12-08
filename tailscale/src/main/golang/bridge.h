#ifndef CATCLUB_TAILSCALE_BRIDGE_H
#define CATCLUB_TAILSCALE_BRIDGE_H

#include <stdint.h>
#include <stdlib.h>

typedef int (*catts_protect_fn)(int fd);
typedef int (*catts_bind_fn)(int fd);
typedef void (*catts_event_fn)(const char *json_str);
typedef char *(*catts_get_interfaces_fn)(void);

void catts_set_callbacks(uintptr_t protect_fn, uintptr_t bind_fn, uintptr_t event_fn, uintptr_t ifaces_fn);
int catts_protect_socket(int fd);
int catts_bind_socket(int fd);
void catts_emit_event(char *json_str);
char *catts_get_interfaces(void);

void catts_log_info(char *msg);
void catts_log_warn(char *msg);
void catts_log_error(char *msg);

#endif
