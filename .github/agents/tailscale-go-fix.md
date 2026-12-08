# Task: repair CatClub's Tailscale Go bridge after an upstream upgrade

CatClub vendors the official Tailscale Go stack in `tailscale/src/main/golang/`.
After the workflow bumps `tailscale.com` in `tailscale/src/main/golang/go.mod`,
the thin JNI bridge in `tailscale/src/main/golang/*.go` may stop compiling
because upstream internal APIs changed.

The build error log is appended below this task.

## Rules

1. Fix only what is needed for the code to compile against the new
   `tailscale.com` version, preserving existing behavior.
2. Keep every exported C symbol and JNI entry point identical, including
   `JNI_OnLoad`, `Java_*` functions, and the JSON field names exchanged with
   Kotlin/Java.
3. Do not change `go.mod`, `go.sum`, dependency versions, or the Tailscale
   release tag; the workflow owns those.
4. Do not run `./tailscale/build-native.sh` (it needs the Android NDK and the
   workflow rebuilds it after your edits). Do not commit or push.
5. Do not refactor unrelated code.

Read the Go files, apply the smallest correct edits, and reply with a short
report: files changed and why.
