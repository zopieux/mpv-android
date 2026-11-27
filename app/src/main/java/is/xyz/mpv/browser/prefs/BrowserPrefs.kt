package `is`.xyz.mpv.browser.prefs

enum class LayoutMode {
    GRID,
    LIST,
}

class BrowserPrefs(
    private val store: KeyValueStore,
) {
    fun getLayoutMode(): LayoutMode {
        val raw = store.getString(KEY_LAYOUT_MODE) ?: return LayoutMode.GRID
        return runCatching { LayoutMode.valueOf(raw) }.getOrDefault(LayoutMode.GRID)
    }

    fun setLayoutMode(mode: LayoutMode) {
        store.putString(KEY_LAYOUT_MODE, mode.name)
    }

    companion object {
        private const val KEY_LAYOUT_MODE = "browser_layout_mode"
    }
}
