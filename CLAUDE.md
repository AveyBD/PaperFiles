# PaperFiles — rules for AI agents and contributors

PaperFiles is an open-source file manager for black-and-white e-ink Android devices
(first target: Onyx Boox Page, Android 11, slow CPU). Package: `com.dhiye.paperfiles`.
Repo: https://github.com/AveyBD/PaperFiles

Read `CONTRIBUTING.md` (the e-ink rules) and `docs/ARCHITECTURE.md` before writing code.

## Hard rules

- **No dependencies.** Android framework only: no AndroidX, AppCompat, Material, RecyclerView, coroutines.
  `app/build.gradle.kts` has no `dependencies` block and must stay that way.
- **No scrolling, no animation, only `@color/ink` and `@color/paper`.**
- **No hard-coded user-visible text.** Every string goes in `res/values/strings.xml` AND `res/values-bn/strings.xml`.
  Use placeholders and plurals; never concatenate sentences. Use `start`/`end`, never `left`/`right`.
- **File system work never runs on the main thread.**
- Icons in `res/drawable/ic_*.xml` are generated from `tools/icons.txt`; do not hand-edit them.
- Keep it small: prefer 30 clear lines over a new abstraction. No DI, no ViewModel, no architecture framework.
- minSdk 26, targetSdk 36. Guard newer APIs with `Build.VERSION.SDK_INT` checks.

## Working in parallel

- Each feature keeps its strings in its own pair of files: `res/values/strings_<feature>.xml` and
  `res/values-bn/strings_<feature>.xml`. `strings.xml` is for the main screen and shared words.
- A feature that needs its own screen gets its own small `Activity` (see `TransferActivity`,
  `StorageActivity`) instead of growing `MainActivity`. Every activity applies `Locales.wrap()` in
  `attachBaseContext` and uses the `Theme.PaperFiles` theme.

## Git

- Commit only when the user asks.
- Commit messages and PRs carry **no AI attribution**: no `Co-Authored-By: Claude…`, no "Generated with" line.

## Build and check

```bash
./gradlew assembleDebug        # must pass with no warnings you introduced
./gradlew lintDebug            # before a release
```

## Language

The project owner talks in Bengali; code, comments, commits and docs are in English.
