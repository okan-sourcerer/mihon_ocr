package eu.kanade.tachiyomi.core.translate

/**
 * Titles, ranks and sects get the English names fan translations use; words
 * readers already know stay romanized.
 */
internal object GenreTerms {

    fun apply(text: String, lang: String): String {
        val entries = entriesByLang[lang] ?: return text
        val keys = entries.map { it.first }
        var out = text
        for ((term, replacement) in entries) {
            out = replace(out, term, replacement, keys)
        }
        return out
    }

    fun isEnglishName(word: String): Boolean = englishNames.contains(word)

    // Spaces keep replacements from merging into adjacent Latin text; Hangul particles stay glued.
    private fun replace(
        text: String,
        term: String,
        replacement: String,
        keys: List<String>,
    ): String {
        if (!text.contains(term)) return text
        val sb = StringBuilder(text.length)
        var from = 0
        while (true) {
            val at = text.indexOf(term, from)
            if (at < 0) break
            val end = at + term.length
            sb.append(text, from, at)
            if (at > 0 && text[at - 1].isAsciiLetter()) {
                sb.append(' ')
            }
            sb.append(replacement)
            val next = text.getOrNull(end)
            if (next != null && (next.isAsciiLetter() || keys.any { text.startsWith(it, end) })) {
                sb.append(' ')
            }
            from = end
        }
        sb.append(text, from, text.length)
        return sb.toString()
    }

    private fun lordForms(titles: Map<String, String>): Map<String, String> =
        titles.mapKeys { "${it.key}님" }.mapValues { "Lord ${it.value}" }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    private val KO_TITLES = mapOf(
        "천마" to "Heavenly Demon",
        "권왕" to "Fist King",
        "권마" to "Fist Demon",
        "검왕" to "Sword King",
        "검마" to "Sword Demon",
        "검황" to "Sword Emperor",
        "검성" to "Sword Saint",
        "독왕" to "Poison King",
        "혈마" to "Blood Demon",
    )

    private val KO_NAMES = mapOf(
        "무림맹" to "Murim Alliance",
        "별호" to "epithet",
        "고수" to "master",
        "내공" to "internal energy",
        "무공" to "martial arts",
        "경공" to "lightness skill",
        "검기" to "sword qi",
        "검강" to "sword aura",
        "천마신교" to "Heavenly Demon Cult",
        "마교" to "Demonic Cult",
        "정파" to "Orthodox Faction",
        "사파" to "Unorthodox Faction",
        "문파" to "sect",
        "장문인" to "Sect Leader",
        "사부" to "Master",
        "사매" to "Junior Sister",
        "소협" to "Young Hero",
        "대협" to "Great Hero",
        "주화입마" to "qi deviation",
        "환골탈태" to "bodily rebirth",
        "운기조식" to "qi circulation",
        "영약" to "spirit elixir",
        "비급" to "secret manual",
        "객잔" to "inn",
        "화산파" to "Mount Hua Sect",
        "무당파" to "Wudang Sect",
        "소림사" to "Shaolin Temple",
        "구화산" to "Mount Jiuhua",
        "인피면구" to "human-skin mask",
        "대공자님" to "Eldest Young Master",
        "대공자" to "Eldest Young Master",
        "공자님" to "Young Master",
        "마도사" to "mage",
        "마도" to "Demonic Path",
    )

    private val KO_LOANWORDS = mapOf(
        "강호" to "Gangho",
        "무림" to "Murim",
        "단전" to "dantian",
    )

    private val ZH_NAMES = mapOf(
        "灵气" to "spiritual qi",
        "靈氣" to "spiritual qi",
        "灵石" to "spirit stone",
        "靈石" to "spirit stone",
        "真气" to "true qi",
        "真氣" to "true qi",
        "内力" to "internal energy",
        "內力" to "internal energy",
        "道友" to "Fellow Daoist",
        "炼气" to "Qi Refining",
        "煉氣" to "Qi Refining",
        "筑基" to "Foundation Establishment",
        "築基" to "Foundation Establishment",
        "金丹" to "Golden Core",
        "元婴" to "Nascent Soul",
        "元嬰" to "Nascent Soul",
        "化神" to "Soul Transformation",
        "渡劫" to "heavenly tribulation",
        "魔尊" to "Demon Lord",
        "仙尊" to "Immortal Lord",
        "剑修" to "sword cultivator",
        "劍修" to "sword cultivator",
        "剑意" to "sword intent",
        "劍意" to "sword intent",
        "掌门" to "Sect Leader",
        "掌門" to "Sect Leader",
        "宗主" to "Sect Master",
    )

    private val ZH_LOANWORDS = mapOf(
        "江湖" to "Jianghu",
        "武林" to "Wulin",
        "丹田" to "dantian",
        "轻功" to "qinggong",
        "輕功" to "qinggong",
        "师兄" to "shixiong",
        "師兄" to "shixiong",
        "师姐" to "shijie",
        "師姐" to "shijie",
        "师弟" to "shidi",
        "師弟" to "shidi",
        "师妹" to "shimei",
        "師妹" to "shimei",
        "师父" to "shifu",
        "師父" to "shifu",
        "师傅" to "shifu",
        "師傅" to "shifu",
        "师尊" to "shizun",
        "師尊" to "shizun",
    )

    private val JA_NAMES = mapOf(
        "結界" to "barrier",
        "奥義" to "secret technique",
    )

    private val JA_LOANWORDS = mapOf(
        "妖怪" to "yokai",
        "式神" to "shikigami",
        "陰陽師" to "onmyoji",
        "忍術" to "ninjutsu",
        "忍者" to "ninja",
        "武士道" to "bushido",
        "道場" to "dojo",
        "師匠" to "shishou",
        "浪人" to "ronin",
        "居合" to "iai",
        "呪術" to "jujutsu",
    )

    private data class TermGroups(
        val names: Map<String, String>,
        val loanwords: Map<String, String>,
        val titles: Map<String, String> = emptyMap(),
    )

    private val groupsByLang: Map<String, TermGroups> = mapOf(
        "ko" to TermGroups(KO_NAMES, KO_LOANWORDS, KO_TITLES),
        "zh" to TermGroups(ZH_NAMES, ZH_LOANWORDS),
        "ja" to TermGroups(JA_NAMES, JA_LOANWORDS),
    )

    private val entriesByLang: Map<String, List<Pair<String, String>>> =
        groupsByLang.mapValues { (_, groups) ->
            val terms = groups.titles + lordForms(groups.titles) + groups.names + groups.loanwords
            terms.entries.sortedByDescending { it.key.length }.map { it.key to it.value }
        }

    private val englishNames: Set<String> = buildSet {
        groupsByLang.values.forEach { groups ->
            addAll(groups.names.values)
            addAll(groups.titles.values)
            addAll(lordForms(groups.titles).values)
        }
    }
}
