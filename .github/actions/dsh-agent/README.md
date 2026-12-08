# dsh-agent — reusable headless DeepSeek Harness agent for CI

Composite action that installs the latest (or a pinned) [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness)
from npm, points it at an OpenAI-compatible endpoint, and runs **one headless
agent task** inside a checked-out repository. It was built for the CatClub
upstream-sync pipeline (merge-conflict resolution and Tailscale Go repair) but is
repository-agnostic: all repository-specific rules live in the task/prompt file
the caller passes in.

## Usage from another repository

```yaml
name: Resolve merge conflicts

on:
  push:
    branches: [main]

jobs:
  resolve:
    runs-on: ubuntu-latest
    permissions:
      contents: write
    steps:
      - uses: actions/checkout@v6
        with:
          fetch-depth: 0

      - name: Let DSH resolve the conflicts
        uses: Pheobe-Southwood/catclub/.github/actions/dsh-agent@main
        with:
          api-key: ${{ secrets.DSH_LLM_API_KEY }}
          task-file: .github/agents/resolve-conflicts.md
          working-directory: .

      - name: Verify and commit
        run: |
          git diff --name-only --diff-filter=U
          git grep -nE '^(<<<<<<< |=======$|>>>>>>> )' -- $(git diff --name-only HEAD) || true
          git add -A && git commit -m "Resolve merge conflicts with DSH agent"
```

The action does **not** commit, push, stage, or run project builds. The calling
workflow owns verification (no conflict markers / no unmerged files / build
green) and publication. That keeps the action safe to reuse for any task, not
just conflict resolution.

Pin `@main` to a commit or tag in production for reproducibility.

## Inputs

| Input | Default | Description |
| --- | --- | --- |
| `task-file` | required | Prompt/task file sent to the agent. Relative paths resolve against `working-directory`; absolute paths are accepted. |
| `api-key` | required | API key passed to DSH as `LLM_API_KEY`. It stays in the process environment and is never written to disk. |
| `working-directory` | `.` | Directory the agent works in. It becomes the session's immutable workspace. |
| `model` | `DeepSeek-V4.1-Flash` | Model id served by the endpoint. |
| `base-url` | `https://ai.cgxyserver.xyz/v1` | OpenAI-compatible API base URL (`api: openai-completions`). |
| `reasoning-effort` | `high` | `off`, `low`, `high`, or `max`. |
| `dsh-version` | `latest` | npm version spec for `@deepseek-ai/dsh`. Pin it when reproducibility matters. |
| `permission-mode` | `danger-full-access` | DSH permission preset applied before the task. |
| `approval-policy` | `never` | DSH approval policy. Headless runs have no interactive approval channel, so `never` is required for unattended use. |
| `timeout-seconds` | `3600` | Wall-clock limit, enforced with GNU `timeout`. |
| `ds-home` | `$RUNNER_TEMP/dsh-home` | DSH home; the shipped `headless` profile is initialized there on first use. |

## Outputs

| Output | Description |
| --- | --- |
| `session-id` | DSH session id; pass it to `dsh --session-id` to continue the conversation. |
| `final-text` | The agent's final answer. |
| `events-file` | NDJSON event stream (`session`, `text`, `thinking`, `tool_call`, `tool_result`, `final`). |
| `dsh-version` | Version of `@deepseek-ai/dsh` actually installed. |

## Requirements

- GitHub-hosted runner (the action runs `actions/setup-node` with Node 24; DSH
  requires Node >= 24.9).
- Outbound HTTPS to the npm registry and the model endpoint.
- `bash`, GNU `timeout`, and `python3` on the runner.
- The `api-key` input must be a secret in the caller repository
  (`secrets.<NAME>`), never a literal.

## How it works

1. Writes a DSH `--patch` overlay into `$DSH_HOME` (not the repository):
   - `llm-pi-ai` gains a custom `ci-proxy` route (`api: openai-completions`,
     `baseURL`, `apiKeyEnv: LLM_API_KEY`, model catalog with reasoning levels);
   - `agent-default-model` selects `ci-proxy` + the requested model and effort.
2. Runs the shipped `headless` profile:
   `dsh --profile headless --patch <overlay> --permission-mode ... --approval-policy never --json - < task-file`.
   A fresh profile is initialized automatically under `$DSH_HOME/profiles/headless`.
3. Parses the event stream: exits 0 only when the process exits 0 **and** the
   final turn reason is `completed`; writes `session-id` / `final-text` outputs
   and prints the final answer.
4. Leaves the event log and stderr in `$RUNNER_TEMP/dsh-agent-logs/`; callers
   can upload that directory as an artifact on failure.

The same implementation is available as a plain script for places where a
composite action cannot be used (for example inside a retry loop):

```sh
LLM_API_KEY=... bash .github/actions/dsh-agent/run-dsh-agent.sh \
  --task-file /tmp/fix-task.md --working-directory .
```

## Security notes

- `danger-full-access` + `approval-policy: never` gives the agent unrestricted
  file and command access on the runner, which is why this action is intended
  for ephemeral, isolated CI runners. For a tighter boundary use
  `permission-mode: workspace-write` and grant extra roots with DSH's
  `--add-dir`, accepting that calls requiring approval will be rejected.
- Prompts, file contents, tool output, and model reasoning may appear in job
  logs. Do not run the action on repositories whose checkout contains secrets.
- The API key is passed through the environment and a DSH `apiKeyEnv` reference;
  it does not appear in the overlay file, the repository, or the action outputs.
