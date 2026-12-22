package dev.amenhancer.module.hook

import android.widget.ImageView

/** Host-owned menu data. The app can release the surface without changing anchor visibility. */
interface TabletTranslationGlass : AutoCloseable {
    fun update(anchor: ImageView, menu: TabletTranslationMenu, onAction: (TabletTranslationAction) -> Unit): Boolean
}
