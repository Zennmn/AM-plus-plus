package dev.amenhancer.module.hook

enum class TabletTranslationAction { PRONUNCIATION, TRANSLATION, LYRICS_MENU }

data class TabletTranslationMenu(
    val songId: Long?,
    val translationActive: Boolean,
    val rows: List<Row>,
    val buttonIconRes: Int,
    val buttonLabel: String,
) {
    data class Row(val action: TabletTranslationAction, val label: String, val iconRes: Int = 0)
}
