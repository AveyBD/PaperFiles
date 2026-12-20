# PaperFiles

**A fast, tiny file manager made for e-ink Android readers** — Onyx Boox, Meebook, Bigme, Hisense and friends.

Ordinary file managers are designed for phones: they scroll, animate, fade and use colour.
On an e-ink screen all of that turns into ghosting, flicker and lag. PaperFiles is built the
other way round: every screen is a still page, drawn once.

<p>
  <img src="docs/screenshots/list.png" width="48%" alt="A folder shown as one page of rows" />
  <img src="docs/screenshots/selection.png" width="48%" alt="Selecting files: selected rows are inverted" />
</p>

*Screenshots from an Onyx Boox Page, with the interface in Bengali.*

## Why it feels fast on e-ink

- **Pages, not scrolling.** A folder is shown one page at a time. One page turn is one clean refresh.
- **Hardware page buttons work**, and so can the volume keys. Swipes turn pages too.
- **Pure black and white.** No greys, no colour, no shadows. A selected row is simply inverted.
- **No animation at all.** No ripples, fades or transitions.
- **Light on slow CPUs.** The list is one custom-drawn view, not hundreds of widgets.
- **No libraries.** Only the Android framework: no AndroidX, no third-party code.
- **Small.** The release APK is about 225 KB.

## Features

**Browse and manage**
- Internal storage, SD cards and USB drives, picked up as they are inserted
- Copy, move, rename, delete, new folder, multi-select
- Sort by name (natural order: *Chapter 2* before *Chapter 10*), date, size or type
- File details, including the full size of a folder
- **Search** by name inside the current folder and everything below it
- **Jump** straight to a page or to a first letter in long folders: tap the page number
- **Places:** bookmarked folders and recently opened files on one screen
- Changes made by other apps show up when you come back, without needless redraws
- Install APK files
- Hidden files toggle, three text sizes

**Books**
- Open a file in your default reader, or choose one with **Open with** (NeoReader, KOReader, …).
  Readers such as KOReader receive the real file location, so reading progress stays next to the book.
- Optional **cover thumbnails** for EPUB, PDF, CBZ and images, dithered to 16 grey levels for e-ink

**Archives**
- Extract zip, cbz, tar, tar.gz and gz; create zip files
- Names in any language survive, and an archive can never write outside the folder you chose

**Wi-Fi transfer**
- Turn it on, open the address shown on the reader in any browser on the same network, enter
  the PIN, and drag books across. No cable, no account, no cloud.

**Calibre**
- **Calibre library:** browse the library of a Calibre content server page by page, search it,
  and download books straight into the current folder; optional covers
- **Calibre wireless connection:** the reader shows up in Calibre as a wireless device, so
  "Send to device" works, Calibre knows which books are on the reader and can remove them.
  Only books Calibre itself sent are ever replaced or deleted.

**Storage usage**
- See how full each volume is and which folders take the space; tap to drill down

**Languages**
- English and বাংলা (Bengali), switchable inside the app. Right-to-left layouts are supported.
  [Adding a language](CONTRIBUTING.md#adding-a-language) takes one file.

**Screen care**
- A manual "Refresh screen" action, and an optional automatic full refresh every few page turns
  to clear ghosting. On Onyx Boox this is the device's own full refresh; elsewhere a short black flash.

## Privacy

No ads, no analytics, no accounts. The network permission is used only by Wi-Fi transfer and
the two Calibre screens, only on your local network, and only while you keep that screen open.
Wi-Fi transfer is protected by a PIN. PaperFiles never contacts the internet.

## Install

Requires Android 8.0 or newer. Releases will be published on the
[Releases page](https://github.com/AveyBD/PaperFiles/releases); until then, build it yourself.

On first start PaperFiles asks for "All files access", which a file manager needs to see your files.

**Onyx Boox note:** Boox may "freeze" newly installed apps. If PaperFiles does not open, long-press
its icon in the Apps screen and turn freezing off.

## Build

You need JDK 17 and the Android SDK (platform 36).

```bash
./gradlew assembleDebug
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Status

PaperFiles is new. Day-to-day features are tested on an Onyx Boox Page (Android 11).
Not yet tested: SD cards and USB drives, the Calibre wireless connection with the Calibre
window itself (it is tested against Calibre's own device driver), and
devices other than the Boox Page. Please [report](https://github.com/AveyBD/PaperFiles/issues)
what you find on your reader.

What is planned next (browsing inside archives, network shares, a first release) is in the
[roadmap](docs/ROADMAP.md).

## Contributing

Translations, bug reports and code are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first:
it explains the e-ink rules every change has to follow. The code is described in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Credits

Icons are from [Lucide](https://lucide.dev) (ISC license), converted to Android vector drawables
with a slightly heavier stroke for e-ink. See [third_party/lucide/LICENSE](third_party/lucide/LICENSE).

## License

PaperFiles is free software, licensed under the [GNU General Public License v3.0](LICENSE).
You may use, study, share and change it; if you distribute a changed version, it must stay
under the same license.

Copyright © 2026 PaperFiles contributors.
