# Task: resolve CatClub merge conflicts with upstream ClashMetaForAndroid

You are working inside a checkout of **CatClub (猫猫俱乐部)**, a fork of
MetaCubeX/ClashMetaForAndroid that integrates official unmodified Tailscale
through the `:tailscale` module and the `:tailscale` process. The repository is
in the middle of a `git merge` of an upstream CFMA release: `MERGE_HEAD` exists
and some files are unmerged.

Resolve the merge so the result compiles, keeps CatClub's product identity, and
keeps both sides' intent wherever they are compatible.

## Already handled by the automation

These files are already resolved and staged before you run; do not undo them:

- `.gitmodules` and the `core/src/foss/golang/clash` gitlink keep the upstream
  (`--theirs`) version.
- Binary asset conflicts (PNG and other binary files) keep CatClub's version.

## Rules

1. Preserve CatClub branding and app identity: the name `猫猫俱乐部`, the
   applicationId `com.catclub.network`, custom icons, `docs/banner.png`, the
   single-image `README.md`, `Updater.kt`, and `file_paths.xml`.
2. Preserve every `:tailscale` integration hook, including the settings and
   build Gradle files, `core/src/main/golang/native/config/{tailscale.go,process.go}`,
   `config.go`, `main.c`, `Bridge.kt`, `Clash.kt`, `Intents.kt`,
   `ServiceStore.kt`, `TailscaleModule.kt`, `ConfigurationModule.kt`,
   `TunService.kt`, `ClashService.kt`, `MainApplication.kt`, `MainActivity.kt`,
   `MainDesign.kt`, `SettingsActivity.kt`, `SettingsDesign.kt`,
   `TailscaleActivity.kt`, `TailscaleDesign.kt`, `AndroidManifest.xml`,
   `strings.xml`, `upstream-versions.json`, and the Linux-only CI workflows.
3. Keep upstream CFMA features and bug fixes unless they contradict rules 1 or
   2. Keep the official `MetaCubeX/mihomo` submodule URL in `.gitmodules`.
4. Resolve every unmerged file into one coherent version. Do not use
   `git checkout --ours` or `git checkout --theirs` for source files; merge the
   content deliberately.
5. Stage the files you resolve with `git add <path>`; do not run `git commit`,
   `git push`, `git tag`, or rewrite history. Do not modify files unrelated to
   the merge.

## Method

- Find unmerged files with `git diff --name-only --diff-filter=U`.
- Inspect the merge with `git log --oneline -5`, `git diff`, and by reading the
  files and their surrounding code.
- Edit files in place, removing the conflict markers and producing a single
  version. Prefer the minimal coherent change; do not refactor unrelated code.
- Stage resolved files with `git add`, then verify on the files you changed: no
  line begins with `<<<<<<< `, no line equals `=======`, no line begins with
  `>>>>>>> `, and `git diff --name-only --diff-filter=U` prints nothing.
- If a file genuinely cannot be resolved safely, leave it unmerged and explain
  why instead of inventing behavior.

Finish with a short report: files resolved, decisions that needed judgement, and
any remaining risks.
