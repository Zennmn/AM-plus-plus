package dev.amenhancer.module.hook

import android.widget.ImageView

/** Host-owned menu data. The app can release the surface without changing anchor visibility. */
interface TabletTranslationGlass : AutoCloseable {
    fun update(anchor: ImageView, menu: TabletTranslationMenu, onAction: (TabletTranslationAction) -> Unit): Boolean
}

enum class TabletTranslationAction { PRONUNCIATION, TRANSLATION, LYRICS_MENU }

data class TabletTranslationMenu(
    val songId: Long?,
    val translationActive: Boolean,
    val rows: List<Row>,
) {
    data class Row(val action: TabletTranslationAction, val label: String, val iconRes: Int = 0)
}
