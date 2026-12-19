# Contributing to PaperFiles

Thank you for helping. PaperFiles has a narrow goal: be the best file manager on slow,
black-and-white e-ink screens. Changes are judged against that goal first.

## The e-ink rules

1. **No scrolling views.** No `ScrollView`, `ListView`, `RecyclerView`. Content is paged.
2. **No animation.** No ripples, transitions, fades, animated drawables or progress spinners.
3. **Two colours only:** `@color/ink` (black) and `@color/paper` (white). No greys, no alpha.
4. **Redraw as little and as rarely as possible.** Every screen change costs a slow, visible refresh.
   Do not show a "loading" state for something that takes less than about half a second.
5. **No new dependencies.** The app uses only the Android framework. Adding a library needs a very good reason.
6. **Nothing slow on the main thread.** File system work goes through the background executor.
7. **Big touch targets** (at least 48dp) and readable text (16sp or more).

## Text and translations

- Never hard-code user-visible text. Add it to `app/src/main/res/values/strings.xml`.
- Never build a sentence by joining strings; use placeholders (`%1$s`) and `<plurals>`.
- Use `start`/`end`, never `left`/`right`, so right-to-left languages work.

### Adding a language

1. Copy `app/src/main/res/values/strings.xml` to `app/src/main/res/values-<tag>/strings.xml` and translate it.
2. Add the tag to `Locales.SUPPORTED` in `app/src/main/java/com/dhiye/paperfiles/util/Locales.kt`.
3. Add the tag to `localeFilters` in `app/build.gradle.kts`.

## Icons

Icons come from Lucide and are generated, not hand-edited. To add one, add a line to
`tools/icons.txt` and run `tools/lucide-to-vector.mjs` (instructions are at the top of that file).

## Code

- Kotlin, 4-space indent, 120 column limit.
- Comments explain *why*, especially when an e-ink constraint is the reason.
- Build with `./gradlew assembleDebug` and test on a real e-ink device if you can; emulators hide refresh problems.

More detail on how the code is organised: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
