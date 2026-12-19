# Architecture

One activity, one custom-drawn list view, a few small helpers. No libraries.

```
com.dhiye.paperfiles
├── ui/
│   ├── MainActivity.kt     the only screen: bars, navigation, dialogs, file actions
│   └── PagedListView.kt    draws one page of rows straight onto the canvas
├── fs/
│   ├── FileItem.kt         one folder entry; size/date are read lazily
│   ├── Sorting.kt          SortBy + comparator (folders first, natural name order)
│   ├── FileTypes.kt        extension -> icon and MIME type
│   ├── FileOps.kt          blocking copy / move / delete / unique names / validation
│   └── FileShareProvider.kt  content:// URIs for opening files in other apps
├── eink/Eink.kt            full-screen refresh (vendor APIs can be added here)
└── util/
    ├── Prefs.kt            SharedPreferences wrapper
    └── Locales.kt          in-app language override
```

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
