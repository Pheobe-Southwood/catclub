#!/usr/bin/env bash
# Run one headless DeepSeek Harness (DSH) agent task in CI.
#
# This script is the implementation behind the `dsh-agent` composite action and
# can also be called directly from a retry loop (a composite action cannot be
# invoked from inside a shell loop).
#
# Required environment:
#   LLM_API_KEY              credential exposed to DSH (never written to disk)
#   DSH_TASK_FILE            prompt/task file, or pass --task-file
# Optional environment (defaults in brackets):
#   DSH_WORKING_DIRECTORY    agent workspace ["."]
#   DSH_MODEL                model id [DeepSeek-V4.1-Flash]
#   DSH_BASE_URL             OpenAI-compatible endpoint [https://ai.cgxyserver.xyz/v1]
#   DSH_REASONING_EFFORT     off | low | high | max ["high"]
#   DSH_VERSION              npm version spec for @deepseek-ai/dsh ["latest"]
#   DSH_PERMISSION_MODE      permission preset [danger-full-access]
#   DSH_APPROVAL_POLICY      approval policy [never]
#   DSH_TIMEOUT_SECONDS      wall-clock limit ["3600"]
#   DSH_HOME                 DSH home ["$RUNNER_TEMP/dsh-home"]
#   DSH_LOG_DIR              events/diagnostics directory ["$RUNNER_TEMP/dsh-agent-logs"]
#   DSH_EVENTS_FILE          NDJSON event stream ["$DSH_LOG_DIR/events.jsonl"]
#   DSH_STDERR_LOG           stderr log ["$DSH_LOG_DIR/stderr.log"]
#
# The script exits non-zero when DSH fails, when the turn does not end with
# reason "completed", or when the model/agent cannot be set up.

set -euo pipefail

TASK_FILE="${DSH_TASK_FILE:-}"
WORKDIR="${DSH_WORKING_DIRECTORY:-.}"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --task-file)
      [ "$#" -ge 2 ] || { echo "error: --task-file needs a value" >&2; exit 2; }
      TASK_FILE="$2"
      shift 2
      ;;
    --working-directory)
      [ "$#" -ge 2 ] || { echo "error: --working-directory needs a value" >&2; exit 2; }
      WORKDIR="$2"
      shift 2
      ;;
    -h|--help)
      sed -n '2,32p' "${BASH_SOURCE[0]}"
      exit 0
      ;;
    *)
      echo "error: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

die() {
  echo "::error::$*" >&2
  exit 1
}

[ -n "$TASK_FILE" ] || die "task file is required (DSH_TASK_FILE or --task-file)"
[ -n "${LLM_API_KEY:-}" ] || die "LLM_API_KEY is empty; pass the api-key input / environment variable"
[ -d "$WORKDIR" ] || die "working directory does not exist: $WORKDIR"

WORKDIR="$(cd "$WORKDIR" && pwd)"
case "$TASK_FILE" in
  /*) ;;
  *) TASK_FILE="$WORKDIR/$TASK_FILE" ;;
esac
[ -f "$TASK_FILE" ] || die "task file does not exist: $TASK_FILE"
TASK_FILE="$(realpath "$TASK_FILE")"
[ -s "$TASK_FILE" ] || die "task file is empty: $TASK_FILE"

DSH_MODEL="${DSH_MODEL:-DeepSeek-V4.1-Flash}"
DSH_BASE_URL="${DSH_BASE_URL:-https://ai.cgxyserver.xyz/v1}"
DSH_REASONING_EFFORT="${DSH_REASONING_EFFORT:-high}"
DSH_VERSION="${DSH_VERSION:-latest}"
DSH_PERMISSION_MODE="${DSH_PERMISSION_MODE:-danger-full-access}"
DSH_APPROVAL_POLICY="${DSH_APPROVAL_POLICY:-never}"
DSH_TIMEOUT_SECONDS="${DSH_TIMEOUT_SECONDS:-3600}"
DSH_HOME="${DSH_HOME:-${RUNNER_TEMP:-/tmp}/dsh-home}"
DSH_LOG_DIR="${DSH_LOG_DIR:-${RUNNER_TEMP:-/tmp}/dsh-agent-logs}"
EVENTS_FILE="${DSH_EVENTS_FILE:-$DSH_LOG_DIR/events.jsonl}"
STDERR_LOG="${DSH_STDERR_LOG:-$DSH_LOG_DIR/stderr.log}"
OVERLAY="$DSH_LOG_DIR/dsh-overlay.yml"

case "$DSH_REASONING_EFFORT" in
  off|low|high|max) ;;
  *) die "unsupported reasoning effort: $DSH_REASONING_EFFORT (expected off|low|high|max)" ;;
esac
case "$DSH_MODEL" in
  *[!A-Za-z0-9._/-]*) die "model id contains unsupported characters: $DSH_MODEL" ;;
esac
case "$DSH_BASE_URL" in
  http://*|https://*) ;;
  *) die "base URL must start with http:// or https://: $DSH_BASE_URL" ;;
esac
case "$DSH_TIMEOUT_SECONDS" in
  *[!0-9]*|"") die "timeout must be a number of seconds: $DSH_TIMEOUT_SECONDS" ;;
esac

NODE_VERSION="$(node -p 'process.versions.node' 2>/dev/null || true)"
if [ -z "$NODE_VERSION" ] || ! node -e '
  const [major, minor] = process.versions.node.split(".").map(Number)
  process.exit(major > 24 || (major === 24 && minor >= 9) ? 0 : 1)
' 2>/dev/null; then
  die "Node.js >= 24.9.0 is required (found: ${NODE_VERSION:-none}); the dsh-agent action sets it up with actions/setup-node"
fi

mkdir -p "$DSH_HOME" "$DSH_LOG_DIR"

if ! command -v dsh >/dev/null 2>&1; then
  for attempt in 1 2 3; do
    echo "Installing @deepseek-ai/dsh@${DSH_VERSION} (attempt ${attempt}/3)..."
    if npm install -g --no-audit --no-fund "@deepseek-ai/dsh@${DSH_VERSION}"; then
      break
    fi
    if [ "$attempt" -eq 3 ]; then
      die "failed to install @deepseek-ai/dsh@${DSH_VERSION} after 3 attempts"
    fi
    sleep 10
  done
fi

DSH_ACTUAL_VERSION="$(dsh --version 2>/dev/null | head -n1 | tr -d '\r')"
[ -n "$DSH_ACTUAL_VERSION" ] || die "dsh is installed but 'dsh --version' printed nothing"

cat > "$OVERLAY" <<YAML
- id: llm-pi-ai
  config:
    providers:
      ci-proxy:
        displayName: CI proxy
        apiKeyEnv: LLM_API_KEY
        api: openai-completions
        baseURL: ${DSH_BASE_URL}
        models:
          - id: ${DSH_MODEL}
            name: ${DSH_MODEL}
            contextWindow: 300000
            input: [text]
            reasoningEfforts:
              off: null
              low: low
              high: high
              max: max
- id: agent-default-model
  config:
    provider: ci-proxy
    model: ${DSH_MODEL}
    reasoningEffort: ${DSH_REASONING_EFFORT}
YAML

echo "DSH version: ${DSH_ACTUAL_VERSION}"
echo "DSH model: ${DSH_MODEL} @ ${DSH_BASE_URL}"
echo "DSH working directory: ${WORKDIR}"
echo "DSH task file: ${TASK_FILE}"
echo "DSH events file: ${EVENTS_FILE}"

cd "$WORKDIR"
set +e
DSH_HOME="$DSH_HOME" DSH_PERMISSION_MODE="$DSH_PERMISSION_MODE" \
  timeout --kill-after=30 "$DSH_TIMEOUT_SECONDS" \
  dsh --profile headless \
    --patch "$OVERLAY" \
    --permission-mode "$DSH_PERMISSION_MODE" \
    --approval-policy "$DSH_APPROVAL_POLICY" \
    --json - < "$TASK_FILE" > "$EVENTS_FILE" 2> "$STDERR_LOG"
DSH_RC=$?
set -e

if [ -s "$STDERR_LOG" ]; then
  echo "--- DSH stderr (tail) ---" >&2
  tail -n 60 "$STDERR_LOG" >&2 || true
fi

if [ "$DSH_RC" -ne 0 ]; then
  if [ -s "$EVENTS_FILE" ]; then
    echo "--- DSH last events ---" >&2
    tail -n 5 "$EVENTS_FILE" >&2 || true
  fi
  die "DSH agent exited with code ${DSH_RC}"
fi

if ! DSH_ACTUAL_VERSION="$DSH_ACTUAL_VERSION" python3 - "$EVENTS_FILE" <<'PY'
import json
import os
import sys
import uuid

events_path = sys.argv[1]
session_id = ""
final_text = None
reason = None
tool_calls = 0
malformed = 0

with open(events_path, encoding="utf-8", errors="replace") as events:
    for raw in events:
        raw = raw.strip()
        if not raw:
            continue
        try:
            event = json.loads(raw)
        except json.JSONDecodeError:
            malformed += 1
            continue
        kind = event.get("type")
        if kind == "session" and isinstance(event.get("sessionId"), str):
            session_id = event["sessionId"]
        elif kind == "tool_call":
            tool_calls += 1
        elif kind == "final":
            final_text = event.get("text") or ""
            reason = (event.get("reason") or {}).get("kind")

print(f"DSH session id: {session_id or '(none)'}")
print(f"DSH tool calls: {tool_calls}")
print(f"DSH final reason: {reason or '(none)'}")
if final_text:
    print("--- DSH final answer ---")
    print(final_text)
    print("--- end DSH final answer ---")

github_output = os.environ.get("GITHUB_OUTPUT")
if github_output:
    delimiter = "DSH_" + uuid.uuid4().hex
    with open(github_output, "a", encoding="utf-8") as out:
        out.write(f"session-id={session_id}\n")
        out.write(f"events-file={events_path}\n")
        out.write(f"dsh-version={os.environ.get('DSH_ACTUAL_VERSION', '')}\n")
        if final_text is not None:
            out.write(f"final-text<<{delimiter}\n{final_text}\n{delimiter}\n")

if malformed:
    print(f"note: ignored {malformed} malformed event line(s)", file=sys.stderr)
if final_text is None:
    print("DSH produced no final event", file=sys.stderr)
    sys.exit(4)
if reason != "completed":
    print(f"DSH turn did not complete successfully (reason={reason!r})", file=sys.stderr)
    sys.exit(5)
PY
then
  if [ -s "$EVENTS_FILE" ]; then
    echo "--- DSH last events ---" >&2
    tail -n 5 "$EVENTS_FILE" >&2 || true
  fi
  die "DSH agent run did not produce a completed turn"
fi

echo "DSH agent run completed."
