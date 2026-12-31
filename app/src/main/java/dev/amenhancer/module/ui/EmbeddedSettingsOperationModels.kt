package dev.amenhancer.module.ui

import dev.amenhancer.module.model.CustomLyricsSources

internal enum class EmbeddedOnlineSource(val id: String) {
    AMLL(CustomLyricsSources.AMLL),
    AM_LYRICS(CustomLyricsSources.AM_LYRICS),
    LUNABEAT(CustomLyricsSources.LUNABEAT),
    QQ_MUSIC(CustomLyricsSources.QQ_MUSIC),
    NETEASE(CustomLyricsSources.NETEASE),
}

internal sealed interface EmbeddedActionResult {
    data class Done(val message: String) : EmbeddedActionResult
    data class Failed(val message: String) : EmbeddedActionResult
}

