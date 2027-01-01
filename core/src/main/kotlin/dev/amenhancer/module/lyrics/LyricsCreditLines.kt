package dev.amenhancer.module.lyrics

import dev.amenhancer.module.CurrentSongDetails
import dev.amenhancer.module.lyrics.source.PlatformSong
import dev.amenhancer.module.lyrics.source.lyricsQueries
import dev.amenhancer.module.model.LyricsTextMatch
import java.text.Normalizer

data class LyricsCreditLine(
    val text: String,
    val hasBackground: Boolean = false,
    val hasTimedWords: Boolean = false,
    val hasDistinctWordTimings: Boolean = false,
)

object LyricsCreditLines {
    private data class MatchedRole(val role: String, val delimited: Boolean, val emptyValue: Boolean = false)

    private val creditSpace = Regex("""[\s\p{Z}]+""")
    private val headerPunctuation = Regex("""[\p{P}\p{Z}\s]+""")
    private val titleAndArtist = Regex("""\S\s+[-–—－]{1,2}(?:\s+\S|\s*[《「『【(\[])""")
    private val bracketedRole = Regex("""^(?:【([^】]+)】|\[([^]]+)])\s*:?""")
    private val labelParenthetical = Regex("""\([^)]+\)""")
    private val roleSeparator = Regex(
        """[/、&・·+]|(?<=[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af])[及与與](?=[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af])|""" +
            """(?<=[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af])(?=[a-z])|""" +
            """(?<=[a-z])(?=[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af])""",
    )
    private val playingCue = Regex("""[独獨]奏|合奏|伴奏|[间間]奏|前奏|尾奏|solo|intro|outro""", RegexOption.IGNORE_CASE)
    private val lowerCasePhrase = Regex("""[a-z][a-z\p{P} ]*""")
    private val platformNotice = Regex(
        """本(?:歌曲|作品)(?:来自|[经經][过過].*授[权權])|""" +
            """(?:[网網]易[云雲]音[乐樂]|qq音[乐樂]|酷狗音[乐樂]|酷我音[乐樂]|汽水音[乐樂]).*?(?:企[划劃]|出品|[计計][划劃]|版[权權])|""" +
            """未[经經](?:著作[权權]人|版[权權]方)?(?:[许許]可|授[权權]).*?(?:翻唱|翻[录錄]|商[业業]|使用|人工智能|追[责責])|""" +
            """(?:\d+[亿億].*流量扶持|商[务務]合作|合作\s*:\s*\S+@\S+)""",
        RegexOption.IGNORE_CASE,
    )

    // Only a complete production label can stand on its own at the beginning of a song.
    private val production = Regex(
        """(?:中|英|日|[韩韓]|[粤粵])文?(?:作[词詞]|填[词詞]|[词詞])|(?:作[词詞]|作曲|[编編]曲)[者人师師]?|填[词詞]人?|[词詞曲]作者|作[编編]曲|""" +
            """(?:作?[词詞]|填[词詞])[/、&・·+]?作?曲(?:[/、&・·+]?[编編]曲?)?|歌[词詞][制製]作|""" +
            """(?:配唱|音[乐樂]|人[声聲]|[执執]行|[联聯]合|共同|[总總]|[协協]力|[创創]意)?[制製]作人|""" +
            """(?:音[乐樂]|出品|[总總]|[执執]行|[项項]目|[联聯]合|[艺藝][术術]|弦[乐樂])?[监監][制製]|""" +
            """(?:[制製]作|[项項]目|音[乐樂]|[艺藝]人|出品|[乐樂][队隊]|歌曲|[营營][销銷])(?:[统統][筹籌]|[协協]力|助理|[团團][队隊]|[企策][划劃]|推[广廣]|[执執]行|[营營][销銷])|""" +
            """(?:音[乐樂]|音[响響]|[制製]作|[艺藝][术術]|[视視][觉覺]|[创創]意|[项項]目)[总總][监監]|(?:[艺藝][术術]|美[术術]|音[乐樂])(?:指[导導]|[设設][计計])|""" +
            """(?:[联聯]合|共同|[总總])(?:出品|[发發]行|[制製]作|[营營][销銷])方?|(?:出品|[发發]行|[制製]作)(?:方|公司|[团團][队隊]|[厂廠]牌)|""" +
            """(?:[和合][声聲音]|弦[乐樂]|管[乐樂]|管弦[乐樂]|合唱|[节節]奏)(?:[编編][写寫排配]|[设設][计計])|""" +
            """(?:人[声聲]|音[频頻乐樂]|数字|數[字位])(?:[编編]|剪)[辑輯]|[制製][谱譜]|[谱譜][务務]|配器|(?:修|[调調])音[师師]|[缩縮]混|""" +
            """(?:(?:人[声聲]|[乐樂]器|弦[乐樂]|[和合][声聲音])?[录錄録]音|混音|母[带帶])(?:(?:工程)?[师師]|工作[室棚]|[室棚]|工程)|""" +
            """(?:人[声聲]|[乐樂]器|弦[乐樂])?[录錄録][制製]|[录錄録]音(?:[监監]督|承[办辦]人)|指[挥揮]|[乐樂][团團]|采样曲|採樣曲|[乐樂]器[独獨]奏|""" +
            """(?:[词詞曲]|作[词詞]|作曲|[词詞]曲|原|原始|次[级級]|[录錄録]音(?:作品)?)版[权權](?:方|管理方?|代理|[运運][营營])?|""" +
            """版[权權](?:方|管理方?|代理|[运運][营營])|(?:[录錄録]音(?:作品)?)?(?:[/、&・·+]|及|与|與)?mv版[权權]|""" +
            """母[带帶](?:[后後]期)?(?:(?:[制製]作|[处處]理)(?:(?:工程)?[师師]|[制製]作人|人)?|(?:工程)?[师師])|母[带帶][后後]期|""" +
            """[后後]期[制製]作|(?:[项項]目|[总總]|音[乐樂]|文案)[企策][划劃](?:宣[传傳])?|(?:宣[传傳发發]|[营營][销銷]|策[划劃])推[广廣]|""" +
            """(?:封面|[视視][觉覺]|平面|美[术術])[设設][计計][师師]?|曲[绘繪]|""" +
            """작사|작곡|편곡|프로듀서|프로듀싱|プロデュース|(?:音楽)?プロデューサー|ミックス|マスタリング|""" +
            """lyricists?|composers?|arrangers?|(?:vocal|executive|recording|strings?executive)?producers?|vocalartist|(?:music)?copyist|""" +
            """music(?:director|supervisor|coordinator)|(?:creative|vocal)director|productioncoordinator|recordingcontractor|""" +
            """vocal(?:direction|editing)|(?:strings?|harmonic|voicing|backingvocal)arrangement|conductor|scoring|instrumentsolo|maininstrumentalists|""" +
            """(?:(?:vocal|instrumental|strings?|orchestra)?recording|mixing|mastering)(?:engineers?|studios?)|""" +
            """(?:lyrics?|words?|music|lyrics?andmusic|musicandlyrics?|written|composed|arranged|produced|prod\.?|recorded|mixed|mastered|(?:special)?(?:guitar|vocal|piano|strings?)?performance)by""",
    )
    private val supporting = Regex(
        """[词詞]|曲|(?:音[乐樂]|人[声聲])?[制製]作|(?:人[声聲]|[和合][声聲音])?[录錄録]音|混音(?:及?母[带帶])?|母[带帶](?:工程)?|[后後]期|""" +
            """[统統][筹籌]|[企策][划劃]|宣[传傳发發]|企宣|宣推|推[广廣]|[营營][销銷]|[发發]行|出品人?|版[权權]|op|sp|""" +
            """配唱|修音|[调調]音|[鸣鳴][谢謝]|特[别別][鸣鳴感][谢謝]|[乐樂][队隊]|合唱[团團]|[顾顧][问問]|""" +
            """녹음|믹싱|마스터링|lyrics?|music|arrangement|recording|mix(?:ing)?|mastering|studio|score|orchestra|choir|consultant""",
    )
    private val instrument = Regex(
        """(?:(?:[电電]子?|木|原[声聲])?吉他|(?:[电電]子?|木|原[声聲])?[贝貝][斯司]|[钢鋼]琴|[键鍵][盘盤]|(?:架子)?鼓[组組]?|""" +
            """弦[乐樂](?:四重奏|[团團])?|(?:第[一二])?(?:小|中|大|低音)?提琴|[萨薩]克斯|小[号號]|[长長][号號]|[圆圓][号號]|大[号號]|富[鲁魯]格[号號]?|""" +
            """口琴|[单單双雙]簧管|[竖豎]琴|手[风風]琴|古[筝箏]|二胡|琵琶|笛子|[长長]笛|[箫簫]|[唢嗩][呐吶]|合成器|打[击擊][乐樂])手?|""" +
            """(?:acoustic|electric|bass)?(?:guitars?|bass)|drums?|percussion|piano|keyboards?|synthesizer|""" +
            """strings?(?:quartet|orchestra)?|violin|viola|cello|sax(?:ophone)?|trumpet|trombone|flute|horn|flugelhorn|tuba|""" +
            """harmonica|clarinet|oboe|harp|accordion|pipa|erhu|zither|ギター|ベース|ドラム|ピアノ|기타|베이스|드럼|피아노""",
    )
    // These may also be performance cues or prose. Only include them between recognized credits.
    private val insideCredits = Regex(
        """人[声聲]|[和合][声聲音]|[主伴]唱|演奏|(?:backing|lead|background)?vocals?|ボーカル|보컬|""" +
            """[编編][写寫辑輯]|文案""",
    )
    private val songInfo = Regex("""演唱|原唱|歌手|歌名|歌曲名|歌唱|歌|唄|vocalist""")

    private fun String.headerKey() = Normalizer.normalize(this, Normalizer.Form.NFKC)
        .replace(headerPunctuation, "").lowercase()

    fun introNames(details: CurrentSongDetails?, match: PlatformSong? = null): List<LyricsTextMatch> {
        val names = details?.lyricsQueries().orEmpty()
        if (match == null || match.title.isBlank() || match.artist.isBlank()) return names
        return (names + LyricsTextMatch(match.title, match.artist)).distinct()
    }

    /** Returns the retained vocal slice [first, last], or `lines.indices` when unchanged. */
    fun vocalRange(lines: List<LyricsCreditLine>, identities: List<LyricsTextMatch> = emptyList()): IntRange {
        if (lines.size < 2) return lines.indices
        val names = identities.flatMap { query ->
            val title = query.title.headerKey()
            val artist = query.artist.headerKey()
            listOf(title, artist, title + artist, artist + title)
        }
        val first = creditCount(lines, intro = true, names)
        val end = lines.size - creditCount(lines, intro = false, names)
        if (first >= end || (first == 0 && end == lines.size)) return lines.indices
        if ((first until end).none { lines[it].text.isNotBlank() || lines[it].hasBackground }) return lines.indices
        return first until end
    }

    private fun String.creditRole(): MatchedRole? {
        val colon = indexOf(':')
        val split = if (colon >= 0) colon else {
            val by = indexOf(" by ", ignoreCase = true)
            if (by >= 0) by + 3 else indexOf(' ')
        }
        if (split <= 0) return null
        val rawLabel = substring(0, split).replace(" ", "").lowercase()
        val label = if (colon >= 0) rawLabel.replace(labelParenthetical, "").ifEmpty { rawLabel } else rawLabel
        val name = substring(split + 1).trim()
        val emptyValue = colon >= 0 && name.isEmpty()
        if (!emptyValue && (name.none(Char::isLetterOrDigit) || name.any { it in "。!?" })) return null
        // Short labels and unpunctuated English bylines also occur in sung sentences.
        if (label.length == 1 && name.length > 4 && name.all { it in '\u3400'..'\u9fff' }) return null
        if (colon < 0 && label.first() in 'a'..'z' && !label.endsWith("by")) return null
        val parts = roleSeparator.split(label)
        val primary = production.matches(label) || (
            colon >= 0 && parts.any(production::matches) &&
                parts.all {
                    production.matches(it) || supporting.matches(it) || insideCredits.matches(it) || songInfo.matches(it)
                }
            )
        val asciiLabel = label.all { it in 'a'..'z' || it in "./&+" }
        if (!emptyValue && (colon < 0 || (!primary && asciiLabel)) && ' ' in name && lowerCasePhrase.matches(name)) return null
        val delimited = colon >= 0 || roleSeparator.containsMatchIn(label)
        if (production.matches(label)) return MatchedRole(label, delimited, emptyValue)
        if (colon >= 0 && (insideCredits.matches(label) || songInfo.matches(label))) return MatchedRole(label, true, emptyValue)
        // A bilingual or compound label is one credit, never two independent confirmations.
        if (!parts.all {
                production.matches(it) || supporting.matches(it) || instrument.matches(it) ||
                    (colon >= 0 && (insideCredits.matches(it) || songInfo.matches(it)))
            }
        ) return null
        if (parts.any(instrument::matches) && (colon < 0 || (!emptyValue && playingCue.matches(name)))) return null
        val role = parts.firstOrNull(production::matches)
            ?: parts.firstOrNull(supporting::matches)
            ?: parts.firstOrNull(instrument::matches)
            ?: parts.firstOrNull(songInfo::matches)
            ?: parts.first()
        return MatchedRole(role, delimited, emptyValue)
    }

    /** Inspect one contiguous edge only. Do not scan through an unknown line or a backing voice. */
    private fun creditCount(lines: List<LyricsCreditLine>, intro: Boolean, names: List<String>): Int {
        var header = ""
        var unknownTitle = false
        var firstRole: String? = null
        var previousBare: String? = null
        var confirmed = false
        var count = 0
        for (i in if (intro) lines.indices else lines.indices.reversed()) {
            val line = lines[i]
            val raw = line.text.trim()
            if (line.hasBackground || '\n' in raw || '\r' in raw) break
            if (raw.isEmpty()) continue
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .replace(creditSpace, " ").replaceFirst(bracketedRole, "$1$2:")
            val length = if (intro) i + 1 else lines.size - i
            if (platformNotice.containsMatchIn(text)) {
                if (firstRole == null) firstRole = "__notice__"
                confirmed = true
                count = length
                continue
            }
            val matched = text.creditRole()
            if (matched == null) {
                if (!intro || firstRole != null || previousBare != null || unknownTitle) break
                val pair = titleAndArtist.containsMatchIn(text)
                val key = text.replace(headerPunctuation, "").lowercase()
                when {
                    key.isNotEmpty() && header + key in names -> {
                        if (line.hasTimedWords && !pair) unknownTitle = true else header += key
                    }
                    header.isEmpty() && pair -> unknownTitle = true
                    else -> break
                }
                continue
            }
            val role = matched.role
            val delimited = matched.delimited
            val explicit = delimited && production.matches(role)
            if (!explicit && ':' !in text && line.hasDistinctWordTimings) break
            if (matched.emptyValue || insideCredits.matches(role)) {
                if (firstRole == null) break
                continue
            }
            if (songInfo.matches(role)) {
                val known = text.substringAfter(':').headerKey() in names
                if (!known && firstRole == null) {
                    // The cached document can arrive before song metadata. Require two other roles.
                    if (!intro) break
                    unknownTitle = true
                }
                if (known && count > 0) count = length
                continue
            }

            // A bare role at either end needs a second bare role, e.g. "作词 甲" next to "作曲 乙".
            val bare = !delimited && !role.endsWith("by")
            val paired = bare && previousBare != null && previousBare != role
            if (firstRole == null && previousBare != null) {
                if (!paired) break
                firstRole = previousBare
            }
            previousBare = role.takeIf { bare }
            if (bare && !paired) continue

            if (firstRole == null) firstRole = role
            val namedCredit = header.isNotEmpty() && delimited && supporting.matches(role)
            if (intro && !unknownTitle && (explicit || namedCredit || role == "lyricsby")) confirmed = true
            if (role != firstRole && !(instrument.matches(role) && instrument.matches(firstRole))) confirmed = true
            if (confirmed) count = length
        }
        if (count > 0) {
            val remaining = if (intro) count until lines.size else 0 until (lines.size - count)
            if (remaining.none { lines[it].text.isNotBlank() || lines[it].hasBackground }) return 0
        }
        return count
    }
}
