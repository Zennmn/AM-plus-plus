package dev.amenhancer.module.lyrics

import android.content.Context
import android.icu.text.Transliterator
import android.os.Build
import dev.amenhancer.module.config.EmbeddedLyricsSourceStore
import dev.amenhancer.module.lyrics.source.AmLyricsClient
import dev.amenhancer.module.lyrics.source.AmllTtmlClient
import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.lyrics.source.FileLunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.HttpLyricTransport
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCache
import dev.amenhancer.module.lyrics.source.LunabeatCatalogCacheSnapshot
import dev.amenhancer.module.lyrics.source.LunabeatClient
import dev.amenhancer.module.model.LyricsTextMatch
import java.io.File

private val cjkNameGap = Regex(
    """(?<=[\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])[\s\p{Z}]+(?=[\u3005\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uac00-\ud7af])""",
)

// Japanese Shinjitai / variant Hanzi not covered by Android ICU Traditional-Simplified.
private val shinjitaiToSimplified: Map<Char, Char> = buildMap {
    val pairs =
        "桜樱気气絵绘駅驿聴听剣剑竜龙黒黑歩步悪恶獣兽暁晓広广変变楽乐辺边蛍萤対对図图売卖読读続续戦战伝传転转芸艺薬药観观権权歓欢" +
        "鉄铁銭钱鉱矿沢泽訳译釈释択择駆驱騒骚験验髪发発发廃废譲让醸酿豊丰挙举満满済济斉齐厳严帰归戯戏拠据経经軽轻継继圏圈県县検检" +
        "険险顕显歳岁雑杂賛赞糸丝児儿収收従从渋涩縦纵処处奨奖焼烧剰剩壌壤嬢娘浄净畳叠粋粹酔醉髄髓瀬濑摂摄専专繊纤捜搜挿插巣巢痩瘦" +
        "総总増增臓脏蔵藏帯带滝泷単单団团弾弹遅迟鋳铸庁厅逓递徳德悩恼脳脑覇霸拝拜抜拔払拂仏佛舗铺穂穗毎每黙默揺摇様样頼赖覧览両两" +
        "猟猎涙泪隷隶霊灵齢龄暦历歴历錬炼労劳実实覚觉栄荣営营円圆縁缘応应仮假価价懐怀壊坏拡扩殻壳勧劝巻卷陥陷亀龟犠牺郷乡恵惠渓溪" +
        "鶏鸡倹俭砕碎斎斋剤剂桟栈歯齿粛肃乗乘隠隐穏稳撃击渇渴掲揭焔焰呪咒"
    var i = 0
    while (i + 1 < pairs.length) {
        put(pairs[i], pairs[i + 1])
        i += 2
    }
}

private val traditionalToSimplified = ThreadLocal<Transliterator?>()

// Normalizes Traditional Chinese and Japanese Shinjitai for platform matching and fallback queries
// without mutating the original Apple Music display names or saved cache keys.
internal fun platformTextKey(text: String): String {
    val compact = text.replace(cjkNameGap, "")
    if (compact.none { it in '\u3400'..'\u9fff' || it in '\uf900'..'\ufaff' }) return compact
    val simplified = if (Build.VERSION.SDK_INT >= 29) {
        val transliterator = traditionalToSimplified.get() ?: runCatching {
            Transliterator.getInstance("Traditional-Simplified")
        }.getOrNull()?.also(traditionalToSimplified::set)
        if (transliterator != null) runCatching { transliterator.transliterate(compact) }.getOrDefault(compact)
        else compact
    } else {
        compact
    }
    var changed = false
    for (c in simplified) {
        if (c in shinjitaiToSimplified) {
            changed = true
            break
        }
    }
    if (!changed) return simplified
    return buildString(simplified.length) {
        for (c in simplified) append(shinjitaiToSimplified[c] ?: c)
    }
}

internal fun createEmbeddedOnlineLyricsImporter(
    catalogCache: (String) -> LunabeatCatalogCache,
    names: List<LyricsTextMatch>,
): CustomLyricsOnlineImporter {
    val indexTransport = HttpLyricTransport(maxResponseBytes = LunabeatClient.INDEX_MAX_BYTES)
    val lyrics = HttpLyricTransport()
    val sources = AutoLyricsSourceResolver.catalogSources(
        amll = AmllTtmlClient(lyrics, indexTransport, catalogCache("amll")),
        amLyrics = AmLyricsClient(lyrics, indexTransport, catalogCache("am-lyrics")),
        lunabeat = LunabeatClient(indexTransport, lyrics, catalogCache("lunabeat")),
    )
    return CustomLyricsOnlineImporter(sources, names)
}

/** All catalog consumers share a file per provider and respect the lyric cache clear generation. */
internal fun embeddedCatalogCache(
    source: String,
    context: Context,
    store: EmbeddedLyricsSourceStore,
    writable: Boolean,
): LunabeatCatalogCache {
    val files = FileLunabeatCatalogCache(File(context.filesDir, "ampp-auto-lyrics/$source"))
    val legacyFiles = FileLunabeatCatalogCache(File(context.filesDir, "ampp-lunabeat-cache"))
    val requestGeneration = ThreadLocal<Long>()
    return object : LunabeatCatalogCache {
        override fun read(): LunabeatCatalogCacheSnapshot? {
            requestGeneration.set(store.generation())
            return files.read() ?: if (source == "lunabeat") legacyFiles.read() else null
        }

        override fun write(manifestJson: String, indexJson: String, etag: String?): Boolean {
            if (!writable) return false
            val generation = requestGeneration.get() ?: return false
            requestGeneration.remove()
            return store.writeIfCurrent(generation) { files.write(manifestJson, indexJson, etag) }
        }
    }
}

