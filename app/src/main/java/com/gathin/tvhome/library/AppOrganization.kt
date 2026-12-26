package com.gathin.tvhome.library

import java.nio.charset.Charset
import java.util.Locale

/**
 * Pure, zero-dependency app categorization, GB2312 Chinese Pinyin initial extraction,
 * and combined group + A-Z initial + keyword filtering for 10-foot TV remote navigation.
 */
object AppOrganization {
    const val GROUP_ALL = ""
    const val GROUP_MEDIA = "media"
    const val GROUP_GAMES = "games"
    const val GROUP_TOOLS = "tools"

    val BUILTIN_GROUPS = arrayOf(GROUP_ALL, GROUP_MEDIA, GROUP_GAMES, GROUP_TOOLS)

    private val MEDIA_HINTS = arrayOf(
        "youtube", "smarttube", "netflix", "disney", "primevideo", "amazon.avod", "hbo", "max",
        "kodi", "plex", "emby", "jellyfin", "afusekt", "cuvee", "vlc", "mpv", "nova", "mxtech",
        "bilibili", "iqiyi", "youku", "tencent", "qqlive", "mgtv", "douyin", "tiktok", "spotify",
        "apple.atve", "twitch", "iptv", "tivimate", "stremio", "infuse", "nplayer", "cinema", "video", "tv"
    )
    private val GAME_HINTS = arrayOf(
        "game", "retroarch", "moonlight", "steam", "geforce", "xbox", "playstation", "ppsspp", "dolphin", "mame"
    )
    private val TOOLS_HINTS = arrayOf(
        "settings", "file", "explorer", "browser", "chrome", "firefox", "vpn", "clash", "v2ray",
        "wireguard", "tailscale", "adb", "downloader", "sendfiles", "launcher", "store", "vending", "clock"
    )

    // Standard GB2312 first-level Hanzi zone boundary codes for A..Z (excluding I, U, V).
    private val GB_BOUNDARIES = intArrayOf(
        0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
        0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
        0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
    )
    private const val GB_LETTERS = "ABCDEFGHJKLMNOPQRSTWXYZ"
    private val GBK: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    /** Auto-classifies an app when no manual custom group has been assigned. */
    fun resolveGroup(pkg: String, label: String, isGameFlag: Boolean, customGroup: String?): String {
        val manual = customGroup?.trim().orEmpty()
        if (manual.isNotEmpty()) return manual
        if (isGameFlag) return GROUP_GAMES
        val lowerPkg = pkg.lowercase(Locale.ROOT)
        val lowerLabel = label.lowercase(Locale.ROOT)
        if (GAME_HINTS.any { it in lowerPkg || it in lowerLabel }) return GROUP_GAMES
        if (TOOLS_HINTS.any { it in lowerPkg || it in lowerLabel }) return GROUP_TOOLS
        if (MEDIA_HINTS.any { it in lowerPkg || it in lowerLabel }) return GROUP_MEDIA
        return GROUP_TOOLS
    }

    /** Returns an uppercase A..Z initial for Latin or GB2312 Chinese labels, or '#' for digits/other. */
    fun initialOf(label: String?): Char {
        val s = label?.trim().orEmpty()
        if (s.isEmpty()) return '#'
        val ch = s[0]
        return when {
            ch in 'a'..'z' -> ch.uppercaseChar()
            ch in 'A'..'Z' -> ch
            ch in '\u4E00'..'\u9FA5' -> hanziInitial(ch)
            else -> '#'
        }
    }

    /** Computes compact initials string for multi-word English or multi-character Chinese names (e.g. "Google Play" -> "GP", "哔哩哔哩" -> "BLBL"). */
    fun initialsAcronym(label: String?): String {
        val s = label?.trim().orEmpty()
        if (s.isEmpty()) return ""
        val sb = StringBuilder(8)
        var newWord = true
        for (ch in s) {
            when {
                ch.isWhitespace() || ch == '-' || ch == '_' -> newWord = true
                ch in '\u4E00'..'\u9FA5' -> {
                    val init = hanziInitial(ch)
                    if (init != '#') sb.append(init)
                    newWord = true
                }
                ch in 'a'..'z' || ch in 'A'..'Z' -> {
                    if (newWord) {
                        sb.append(ch.uppercaseChar())
                        newWord = false
                    }
                }
                else -> newWord = true
            }
            if (sb.length >= 10) break
        }
        return sb.toString()
    }

    // Common TV app Hanzi outside GB2312 Level-1 (0xB0A1..0xD7F9, e.g. 哔哩哔哩/咪咕/酷喵/抖音/芒果).
    private val EXTRA_HANZI = mapOf(
        '哔' to 'B', '哩' to 'L', '咪' to 'M', '咕' to 'G', '喵' to 'M', '酷' to 'K',
        '芒' to 'M', '抖' to 'D', '魅' to 'M', '讯' to 'X', '奇' to 'Q', '艺' to 'Y',
        '搜' to 'S', '狐' to 'H', '贝' to 'B', '钉' to 'D', '飞' to 'F', '虎' to 'H',
        '牙' to 'Y', '斗' to 'D', '鱼' to 'Y', '韩' to 'H', '剧' to 'J', '优' to 'Y'
    )

    private fun hanziInitial(ch: Char): Char {
        EXTRA_HANZI[ch]?.let { return it }
        val cs = GBK ?: return '#'
        val bytes = ch.toString().toByteArray(cs)
        if (bytes.size != 2) return '#'
        val code = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (code < GB_BOUNDARIES[0] || code > 0xD7F9) return '#'
        var lo = 0; var hi = GB_BOUNDARIES.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (GB_BOUNDARIES[mid] <= code) lo = mid + 1 else hi = mid - 1
        }
        return if (hi in GB_LETTERS.indices) GB_LETTERS[hi] else '#'
    }

    /** Combined predicate for Group Tab + A-Z Quick Ribbon + optional keyword/acronym filter. */
    fun matches(
        label: String,
        pkg: String,
        resolvedGroup: String,
        activeGroup: String,
        activeInitial: Char?,
        query: String
    ): Boolean {
        if (activeGroup.isNotEmpty() && !activeGroup.equals(resolvedGroup, ignoreCase = true)) return false
        if (activeInitial != null && initialOf(label) != activeInitial) return false
        val q = query.trim()
        if (q.isEmpty()) return true
        if (label.contains(q, ignoreCase = true) || pkg.contains(q, ignoreCase = true)) return true
        val upperQ = q.uppercase(Locale.ROOT)
        return initialsAcronym(label).contains(upperQ)
    }
}
