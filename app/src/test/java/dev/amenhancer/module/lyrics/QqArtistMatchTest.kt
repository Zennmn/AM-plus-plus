package dev.amenhancer.module.lyrics

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.AutoLyricsSourceResolver
import dev.amenhancer.module.lyrics.source.LyricHttpTransport
import dev.amenhancer.module.lyrics.source.PlatformLyricsClient
import dev.amenhancer.module.model.CustomLyricsSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class QqArtistMatchTest {
    @Test fun qqComparesHanNamesWithoutChangingQueryOrAcceptingOtherRecordings() {
        val title = "名も無き詩人のように"
        val song = CurrentSongDetails(42L, title, "中島 美嘉", 274_500L)
        val mid = "002RGQGi1HkAdE"
        val http = object : LyricHttpTransport {
            override fun get(url: String) = when {
                "DoSearchForQQMusicDesktop" in url ->
                    """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[{"mid":"$mid","title":"$title","name":"$title","singer":[{"name":"中岛美嘉"}],"album":{"name":""},"interval":275}]}}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]A(1000,400)B(1400,500)"}}}"""
                else -> null
            }
        }
        val client = PlatformLyricsClient(http, { true }, textKey = ::platformTextKey)
        val resolver = AutoLyricsSourceResolver(emptyList(), client)
        fun match(details: CurrentSongDetails) =
            resolver.fetch(42L, listOf(CustomLyricsSources.QQ_MUSIC), details)

        val hit = match(song)
        assertEquals(mid, hit?.platformId)
        assertEquals(song.artist, hit?.textMatch?.artist)
        assertNull(match(song.copy(artist = "中島 美香")))
        assertNull(match(song.copy(artist = "中島 / 美嘉")))
        assertNull(match(song.copy(title = "$title (Live)")))
        assertNull(match(song.copy(durationMs = 270_000L)))
        assertEquals("A B", platformTextKey("A B"))
        assertEquals("加藤ミリヤ", platformTextKey("加藤 ミリヤ"))
    }

    @Test fun platformTextKeyNormalizesTraditionalAndJapaneseShinjitaiAcrossBothPlatforms() {
        assertEquals("说好不哭", platformTextKey("說好不哭"))
        assertEquals("米津玄师", platformTextKey("米津玄師"))
        assertEquals("樱流し", platformTextKey("桜流し"))
        assertEquals("天气の子", platformTextKey("天気の子"))
        assertEquals("夜に驱ける", platformTextKey("夜に駆ける"))
        assertEquals("绿黄色社会", platformTextKey("緑黄色社会"))
        assertEquals("黑猫与步绘驿剑龙", platformTextKey("黒猫与歩絵駅剣竜"))

        val yrc = """{"code":200,"yrc":{"lyric":"[500,900](500,500,0)春(1000,400,0)风"}}"""
        val ncmHttp = object : LyricHttpTransport {
            override fun get(url: String) = when {
                "cloudsearch" in url -> """{"code":200,"result":{"songs":[
                    {"id":501,"name":"说好不哭","ar":[{"name":"周杰伦"}],"al":{"name":"说好不哭"},"dt":222000},
                    {"id":502,"name":"樱流し","ar":[{"name":"米津玄师"}],"al":{"name":"Album"},"dt":280000}
                ]}}"""
                "/lyric/v1" in url -> yrc
                else -> null
            }
        }
        val ncmResolver = AutoLyricsSourceResolver(
            emptyList(),
            PlatformLyricsClient(ncmHttp, { true }, textKey = ::platformTextKey),
        )
        assertEquals(
            "501",
            ncmResolver.fetch(1L, listOf(CustomLyricsSources.NETEASE), CurrentSongDetails(1L, "說好不哭", "周杰倫", 222_000L))?.platformId,
        )
        assertEquals(
            "502",
            ncmResolver.fetch(2L, listOf(CustomLyricsSources.NETEASE), CurrentSongDetails(2L, "桜流し", "米津玄師", 280_000L))?.platformId,
        )

        val qqHttp = object : LyricHttpTransport {
            override fun get(url: String) = when {
                "DoSearchForQQMusicDesktop" in url -> """{"code":0,"req":{"code":0,"data":{"body":{"song":{"list":[
                    {"mid":"001234567890aa","title":"樱流し","name":"樱流し","singer":[{"name":"米津玄师"}],"album":{"name":""},"interval":280}
                ]}}}}}"""
                "GetPlayLyricInfo" in url ->
                    """{"code":0,"req":{"code":0,"data":{"lyric":"[1000,900]A(1000,400)B(1400,500)"}}}"""
                else -> null
            }
        }
        val qqResolver = AutoLyricsSourceResolver(
            emptyList(),
            PlatformLyricsClient(qqHttp, { true }, textKey = ::platformTextKey),
        )
        assertEquals(
            "001234567890aa",
            qqResolver.fetch(3L, listOf(CustomLyricsSources.QQ_MUSIC), CurrentSongDetails(3L, "桜流し", "米津玄師", 280_000L))?.platformId,
        )

        // Spot-check combined ICU Traditional-Simplified + Shinjitai coverage.
        val samplePairs = "桜樱気气絵绘駅驿聴听剣剑竜龙黒黑歩步悪恶広广変变楽乐辺边蛍萤対对図图売卖読读続续戦战伝传転转芸艺薬药観观権权歓欢鉄铁銭钱鉱矿沢泽訳译釈释択择駆驱騒骚験验髪发発发廃废証证譲让醸酿豊丰挙举満满済济斉齐厳严帰归偽伪緑绿涙泪類类隷隶霊灵齢龄暦历歴历練练錬炼労劳録录実实覚觉呪咒"
        var i = 0
        while (i + 1 < samplePairs.length) {
            assertEquals(samplePairs[i + 1].toString(), platformTextKey(samplePairs[i].toString()))
            i += 2
        }
    }
}
