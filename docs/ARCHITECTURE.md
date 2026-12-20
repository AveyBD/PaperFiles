# Architecture

A main activity with a custom-drawn list view, two small side screens, and a few helpers. No libraries.

```
com.dhiye.paperfiles
├── ui/
│   ├── MainActivity.kt      the file manager: bars, navigation, dialogs, file actions
│   ├── PagedListView.kt     draws one page of file rows straight onto the canvas
│   ├── TransferActivity.kt  Wi-Fi transfer screen (address, PIN, status)
│   ├── StorageActivity.kt   storage usage screen
│   ├── UsageListView.kt     custom-drawn paged rows with size bars
│   ├── SearchActivity.kt    search screen (+ SearchListView)
│   ├── PlacesActivity.kt    bookmarks and recent files (+ PlacesListView)
│   ├── JumpDialog.kt        jump to a page or first letter (+ JumpIndex, pure logic)
│   ├── CalibreLibraryActivity.kt, BookListView.kt, CalibreCovers.kt
│   └── CalibreDeviceActivity.kt
├── fs/
│   ├── FileItem.kt          one folder entry; size/date are read lazily
│   ├── Sorting.kt           SortBy + comparator (folders first, natural name order)
│   ├── FileTypes.kt         extension -> icon and MIME type
│   ├── FileOps.kt           blocking copy / move / delete / unique names / validation
│   ├── Archives.kt          zip, tar, gzip extraction and zip creation
│   ├── Thumbnails.kt        cover extraction, e-ink dithering, memory + disk cache
│   ├── DiskUsage.kt         one-pass folder size tree for the storage screen
│   ├── FileSearch.kt        cancellable name search over a folder tree
│   └── FileShareProvider.kt content:// URIs for opening files in other apps
├── net/
│   ├── TransferServer.kt    small HTTP server for Wi-Fi transfer
│   ├── CalibreClient.kt     Calibre content server client (JSON API, Digest/Basic sign-in)
│   └── CalibreDevice.kt     Calibre "wireless device" protocol engine
├── eink/Eink.kt             full refresh: Onyx native call by reflection, black flash elsewhere
└── util/
    ├── Prefs.kt             SharedPreferences wrapper
    ├── Places.kt            bookmarks and recent files store
    └── Locales.kt           in-app language override
```

`Archives`, `DiskUsage`, `TransferServer`, `FileOps` and `Sorting` use no Android classes, so
they can be compiled and tested on a desktop JVM.

## Why a custom-drawn list

`PagedListView` is a single `View`. It does not create a child view per row; `onDraw` paints
icons, text and rules for the rows of the current page. On a slow CPU this removes view
inflation, measurement and layout passes entirely, and it guarantees exactly one redraw per
page turn, which is what an e-ink panel wants.

Row count is derived from the view height: `rows = floor(height / minRowHeight)` and the rows
are then stretched to fill the height exactly, so there is never a half row.

## PagedListView contract

```kotlin
class PagedListView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    interface Listener {
        fun onItemClick(index: Int)        // index into the full item list
        fun onItemLongClick(index: Int)
        /** Called whenever page or pageCount changes (setItems, page turn, resize). */
        fun onPageChanged(page: Int, pageCount: Int)
    }
    var listener: Listener?
    var selectionMode: Boolean                    // draws a check box at the start of each row
    var isItemSelected: (FileItem) -> Boolean     // selected rows are drawn inverted
    var textSizeLevel: Int                        // 0 normal, 1 large, 2 extra large
    var emptyMessage: CharSequence?               // centred text when there are no items
    val page: Int                                 // 0-based
    val pageCount: Int                            // at least 1
    val rowsPerPage: Int
    fun setItems(items: List<FileItem>, page: Int = 0)
    fun nextPage(): Boolean                       // false when already on the last page
    fun prevPage(): Boolean
    fun goToPage(page: Int)                       // clamped
    fun refresh()                                 // redraw after selection changed
    var thumbnails: Thumbnails?                   // null = type icons only
}
```

Gestures: tap, long press, horizontal fling (direction follows layout direction) and vertical
fling both turn pages. There is no pressed-state highlight: it would cost an extra refresh.

## MainActivity

- Layout (`res/layout/activity_main.xml`), top to bottom: top bar, 2dp rule, list area
  (`PagedListView` plus a permission panel), action bar (only while selecting or while
  something is waiting to be pasted), bottom pager bar (previous, "3 / 12", next).
- State: current folder, current storage root, item list, selection set, clipboard
  (files + copy/cut), remembered page per folder.
- Background work: one single-thread `Executor`; results are posted back with a `Handler`.
  A generation counter drops results of folder loads that are no longer wanted.
- Menus and prompts are plain `AlertDialog`s (the theme removes their animations and shadows).
- Keys: `PAGE_UP/PAGE_DOWN`, d-pad left/right, and (if enabled) volume keys turn pages.
- Back: leave selection mode, else go to the parent folder, else leave the app.

## Storage access

- Android 11+: `MANAGE_EXTERNAL_STORAGE` ("All files access"), requested through system settings.
- Android 8–10: `READ/WRITE_EXTERNAL_STORAGE` runtime permissions (+ `requestLegacyExternalStorage`).
- Storage roots are derived from `getExternalFilesDirs(null)` by cutting each path at `/Android/`.

## Languages

`Locales.wrap()` is applied in `attachBaseContext`. Changing the language stores the tag and
recreates the activity. `Locale.setDefault` is updated so dates, sizes and digits follow.

## Page keys and focus

Both list views keep input focus from the moment they are attached. Without that, Android uses
the first page-key press only to leave touch mode and give focus to some view, and the first
page turn is lost.

## Wi-Fi transfer

`TransferServer` is a plain `ServerSocket` HTTP server that lives only while `TransferActivity`
is on screen. It serves one folder: every requested path is resolved against that root and
refused unless its canonical path stays inside it. Access needs a 4-digit PIN (five wrong tries
lock it for 30 seconds), which sets a `SameSite=Strict`, `HttpOnly` session cookie. Uploads are
streamed to a temporary file and renamed when complete; existing files are never overwritten.

## Cover thumbnails

`Thumbnails` loads all covers of a page on one background thread and reports back once, so a
page costs at most one extra screen refresh. Results (including failures) are cached on disk.

## Calibre

`CalibreClient` talks to the content server's `/ajax` JSON API. It fetches the ids of a whole
search result once and the details only for the page on screen. `CalibreLibraryActivity` and
`BookListView` show it.

`CalibreDevice` speaks the protocol of Calibre's "smart device app" driver: it finds Calibre by
UDP broadcast, connects by TCP and then answers Calibre's requests while `CalibreDeviceActivity`
is open. Paths sent by Calibre are treated as hostile and cleaned so they stay inside the
destination folder. A JSON index in the app's private storage records which files Calibre sent;
only those files are ever replaced, deleted or sent back. Neither class imports Android code,
so both are tested on a desktop JVM, `CalibreDevice` against Calibre's real driver.

## Coming back to the app

On resume `MainActivity` compares a cheap stamp of the current folder (its modification time, the
number of visible names and a hash of them) with the one taken at the last listing, on the
background thread. It reloads only when they differ, so returning from a reader never redraws an
unchanged list.

## Onyx refresh

Onyx firmware adds `View.refreshScreen(int)` and allows apps to call it. `Eink` looks it up by
reflection only when the manufacturer is ONYX and uses mode 98 (GC16, full). Anything else, or
any failure, falls back to the black flash. No hidden-API bypass is used.
