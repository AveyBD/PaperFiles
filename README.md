# PaperFiles

A fast, tiny file manager made for **e-ink** Android devices (Onyx Boox, Meebook, Bigme, Hisense and friends).

Ordinary file managers are designed for phones: they scroll, animate, fade and use colour.
On an e-ink screen all of that turns into ghosting, flicker and lag. PaperFiles is built the other way round.

## Principles

- **Pages, not scrolling.** A folder is shown one page at a time. One page turn = one clean screen refresh.
- **Hardware page buttons work.** Page-turn keys (and optionally the volume keys) flip pages.
- **Pure black and white.** No greys, no colour, no shadows. Selection is shown by inverting the row.
- **No animation at all.** No ripples, fades or transitions.
- **Light on slow CPUs.** No AndroidX, no third-party libraries. The list is a single custom-drawn view.
- **Small.** The release APK is well under 1 MB.
- **Every language welcome.** All text lives in string resources; right-to-left layouts are supported.
- **Private.** No network permission, no analytics, no ads.

## Features

- Browse internal storage, SD cards and USB drives
- Open files in your reader or any other app
- Copy, move, rename, delete, new folder, multi-select
- Sort by name (natural order), date, size or type
- Hidden files toggle, three text sizes
- Manual and automatic full-screen refresh to clear ghosting
- In-app language switch (English, বাংলা; more are easy to add)

Planned: bookmarks and recent files, search, Wi-Fi transfer from a computer, zip support, cover thumbnails.
See [docs/ROADMAP.md](docs/ROADMAP.md).

## Build

Requirements: JDK 17 and the Android SDK (platform 36).

```bash
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`. Install it with:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 8.0 or newer.

## Contributing

Translations, bug reports and code are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first;
it explains the e-ink rules every change has to follow, and how to add a language.

## Credits

Icons are from [Lucide](https://lucide.dev) (ISC license), converted to Android vector drawables
with a slightly heavier stroke for e-ink. See `third_party/lucide/LICENSE`.

## License

To be decided before the first release.
