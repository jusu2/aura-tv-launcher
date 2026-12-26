package com.gathin.tvhome.cards
import com.gathin.tvhome.R
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Resources
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.TreeMap
import java.util.function.Supplier

/** Guard around module cards: the first catchable error disables cards for the session without crashing Home. */
object CardFeature {
    fun interface Step<T> { @Throws(Exception::class) fun run(): T }
    fun interface Reporter { fun failed(t: Throwable) }

    @Volatile private var broken = false
    var reporter = Reporter { t -> Log.w(Cards.TAG, "module cards switched off for this session: $t") }

    fun working(): Boolean = !broken
    fun reset() { broken = false }

    fun <T> run(step: Step<T>, fallback: T): T {
        if (broken) return fallback
        return try {
            step.run()
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            broken = true
            runCatching { reporter.failed(e) }
            fallback
        }
    }
}

/**
 * Module cards discovery, bounded XML parser, signing certificate pinning, and decision store.
 * Uses plain character loops (no regexes) so runtime behavior matches JVM unit tests identically.
 */
object Cards {
    const val CATEGORY = "com.gathin.tvhome.category.DOCK_CARD"
    const val META_DATA = "com.gathin.tvhome.card"
    const val SPEC_SUPPORTED = 1
    const val TAG = "TvHomeCards"
    const val MAX_DECLARED = 32
    const val MAX_SHOWN = 8
    const val MAX_RECORDS = 128
    const val MAX_EVENTS = 64
    const val MAX_DEPTH = 2
    const val MAX_ATTRIBUTES = 16
    const val LABEL_MAX = 24
    const val CAPTION_MAX = 32
    const val STORE_FILE = "cards.json"
    const val DECISION_SHOW = "show"
    const val DECISION_HIDE = "hide"

    private const val TEXT_PUNCTUATION = ".&+'-"
    private val RESERVED_ANYWHERE = arrayOf("verified", "official")
    private val RESERVED_EXACT = setOf(
        "tvvibehack", "cleanyourtv", "settings", "inputs", "livetv", "home", "defaulthome", "wifi", "av"
    )
    private const val RESERVED_PREFIX = "hdmi"

    private const val HEADER = "{\"version\":2,\"records\":["
    private const val FOOTER = "]}"
    private const val F_PACKAGE = "{\"package\":\""
    private const val F_DIGEST = "\",\"signer_sha256\":\""
    private const val F_LABEL = "\",\"label\":\""
    private const val F_DECISION = "\",\"decision\":\""
    private const val F_FIRST_SEEN = "\",\"first_seen\":"
    private const val F_DECIDED_AT = ",\"decided_at\":"

    enum class State { NEW, RESIGNED, RELABELLED, SHOWN, HIDDEN }

    class Card(
        val pkg: String,
        val component: ComponentName?,
        val label: String,
        val appLabel: String,
        val caption: String?,
        val accent: Int,
        val digest: String,
        val state: State
    ) {
        fun pending(): Boolean = state == State.NEW || state == State.RESIGNED || state == State.RELABELLED
    }

    class Record(
        val pkg: String,
        val digest: String,
        val label: String,
        val decision: String,
        val firstSeen: Long,
        val decidedAt: Long
    )

    class Declared(
        val spec: Int,
        val label: String,
        val caption: String?,
        val accent: Int
    )

    class CardException(reason: String) : Exception(reason)

    fun discover(
        ctx: Context, hidden: Set<String>, recordSource: Supplier<Map<String, Record>>, leanback: List<ResolveInfo>
    ): List<Card> {
        if ((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) selfCheck()
        val pm = ctx.packageManager
        val declared = try {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(CATEGORY), PackageManager.GET_META_DATA)
        } catch (e: Exception) { Log.w(TAG, "card query failed: $e"); return emptyList() }
        if (declared.isEmpty()) return emptyList()
        val records = recordSource.get()

        val tiles = HashSet<String>()
        val names = HashMap<String, MutableSet<String>>()
        for (ri in leanback) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName
            tiles.add(ComponentName(pkg, ai.name).flattenToString())
            try {
                addName(names, ri.loadLabel(pm).toString(), pkg)
                addName(names, ai.applicationInfo.loadLabel(pm).toString(), pkg)
            } catch (e: Exception) { Log.w(TAG, "$pkg: label unreadable, $e") }
        }
        val uiNames = uiNames(ctx.resources)
        val seen = HashSet<String>()
        val out = ArrayList<Card>()

        declared.forEachIndexed { i, ri ->
            if (i >= MAX_DECLARED) { Log.w(TAG, "more than $MAX_DECLARED cards declared; the rest are ignored"); return@forEachIndexed }
            val pkg = ri.activityInfo?.packageName ?: "?"
            try {
                val card = read(ctx, pm, ri, tiles, names, uiNames, hidden, seen, records)
                seen.add(card.pkg); out.add(card)
            } catch (e: CardException) { Log.w(TAG, "$pkg: ${e.message}") }
            catch (e: Exception) { Log.w(TAG, "$pkg: $e") }
        }
        val kept = resolveClashes(out, records)
        for (c in out) if (c !in kept) Log.w(TAG, "${c.pkg}: another card is also named '${c.label}'")
        return kept
    }

    fun resolveClashes(cards: List<Card>, records: Map<String, Record>): List<Card> {
        val groups = cards.groupBy { fold(it.label) }
        return cards.filter { c ->
            val group = groups[fold(c.label)]!!
            if (group.size == 1) true
            else group.filterNot { it.pending() }.minWithOrNull(
                compareBy<Card> { records[it.pkg]?.firstSeen ?: Long.MAX_VALUE }.thenBy { it.pkg }
            ) === c
        }
    }

    @Throws(Exception::class)
    private fun read(
        ctx: Context, pm: PackageManager, ri: ResolveInfo, tiles: Set<String>,
        names: Map<String, Set<String>>, uiNames: Set<String>, hidden: Set<String>,
        seen: Set<String>, records: Map<String, Record>
    ): Card {
        val ai = ri.activityInfo ?: throw CardException("not an activity")
        val pkg = ai.packageName
        if (pkg == ctx.packageName) throw CardException("the launcher itself")
        if (pkg in hidden) throw CardException("listed in hidden_apps")
        if (pkg in seen) throw CardException("declares a second card; one per package is read")
        if (!ai.exported || !ai.enabled || !ai.applicationInfo.enabled) throw CardException("card activity is not exported and enabled")
        val component = ComponentName(pkg, ai.name)
        if (component.flattenToString() !in tiles) throw CardException("card activity has no LEANBACK_LAUNCHER intent filter")

        val xml = ai.loadXmlMetaData(pm, META_DATA)
            ?: throw CardException("no <meta-data android:name=\"$META_DATA\" android:resource=...>")
        val d = try { parse(xml) } finally { xml.close() }
        if (d.spec != SPEC_SUPPORTED) throw CardException("spec ${d.spec} is not supported (this launcher reads spec $SPEC_SUPPORTED)")

        val digest = digest(pm, pkg)
        val folded = fold(d.label)
        val r = records[pkg]
        val state = when {
            r == null -> State.NEW
            r.digest != digest -> State.RESIGNED
            r.label != folded -> State.RELABELLED
            r.decision == DECISION_SHOW -> State.SHOWN
            else -> State.HIDDEN
        }
        val pending = state == State.NEW || state == State.RESIGNED || state == State.RELABELLED
        if (isReserved(folded, uiNames)) throw CardException("label '${d.label}' is reserved")
        if (pending && isTaken(folded, pkg, names)) throw CardException("label '${d.label}' is the name of another installed app")
        val appLabel = cleanLabel(ai.applicationInfo.loadLabel(pm).toString(), pkg)
        if (pending && isTaken(fold(appLabel), pkg, names)) throw CardException("app label '$appLabel' is the name of another installed app")
        return Card(pkg, component, d.label, appLabel, d.caption, d.accent, digest, state)
    }

    private fun addName(names: MutableMap<String, MutableSet<String>>, label: String, pkg: String) {
        val key = fold(label)
        if (key.isNotEmpty()) names.getOrPut(key) { HashSet() }.add(pkg)
    }

    private fun uiNames(res: Resources): Set<String> = intArrayOf(
        R.string.app_name, R.string.settings, R.string.inputs, R.string.choose_input, R.string.wifi,
        R.string.live_tv, R.string.home_settings, R.string.app_library, R.string.dream_name
    ).mapTo(HashSet()) { fold(res.getString(it)) }

    fun shown(cards: List<Card>): List<Card> =
        cards.filter { it.state == State.SHOWN }.sortedWith(::byLabel).take(MAX_SHOWN)

    fun firstPending(cards: List<Card>): Card? =
        cards.filter { it.pending() }.minByOrNull { it.pkg }

    fun byLabel(a: Card, b: Card): Int =
        a.label.compareTo(b.label, ignoreCase = true).let { if (it != 0) it else a.pkg.compareTo(b.pkg) }

    @Throws(Exception::class)
    fun parse(p: XmlPullParser): Declared {
        var events = 0
        var found: Declared? = null
        var type = p.eventType
        while (type != XmlPullParser.END_DOCUMENT) {
            if (++events > MAX_EVENTS) throw CardException("more than $MAX_EVENTS XML events")
            if (type == XmlPullParser.START_TAG) {
                if (p.depth > MAX_DEPTH) throw CardException("XML nested deeper than $MAX_DEPTH")
                if (p.depth == 1) {
                    if (found != null) throw CardException("more than one root element")
                    if (p.name != "card") throw CardException("root element is <${p.name}>, expected <card>")
                    found = readCard(p)
                }
            }
            type = p.next()
        }
        return found ?: throw CardException("no <card> element")
    }

    @Throws(Exception::class)
    private fun readCard(p: XmlPullParser): Declared {
        val count = p.attributeCount
        if (count > MAX_ATTRIBUTES) throw CardException("more than $MAX_ATTRIBUTES attributes on <card>")
        var spec: String? = null; var label: String? = null; var caption: String? = null; var accent: String? = null
        for (i in 0 until count) {
            if (!p.getAttributeNamespace(i).isNullOrEmpty()) continue
            val name = p.getAttributeName(i)
            if (name == null || name.length > 8) continue
            when (name) {
                "spec" -> spec = p.getAttributeValue(i)
                "label" -> label = p.getAttributeValue(i)
                "caption" -> caption = p.getAttributeValue(i)
                "accent" -> accent = p.getAttributeValue(i)
            }
        }
        if (spec.isNullOrEmpty() || spec.length > 3 || !isDigits(spec)) throw CardException("spec is missing or not a small integer")
        checkLabel(label)?.let { throw CardException(it) }
        checkCaption(caption)?.let { throw CardException(it) }
        var colour = 0
        if (!accent.isNullOrEmpty()) {
            if (isReference(accent)) throw CardException("accent is a resource reference; write #RRGGBB itself")
            colour = parseAccent(accent)
            if (colour == 0) throw CardException("accent is not #RRGGBB")
        }
        return Declared(spec.toInt(), label!!, caption?.takeIf { it.isNotEmpty() }, colour)
    }

    fun checkLabel(label: String?): String? = when {
        label.isNullOrEmpty() -> "label is missing"
        label.length > LABEL_MAX -> "label is longer than $LABEL_MAX characters"
        isReference(label) -> "label is a resource reference; write the text itself"
        !isText(label) -> "label has characters outside A-Z a-z 0-9 space . & + ' -"
        label.first() == ' ' || label.last() == ' ' -> "label starts or ends with a space"
        fold(label).isEmpty() -> "label has no letter or digit"
        else -> null
    }

    fun checkCaption(caption: String?): String? = when {
        caption.isNullOrEmpty() -> null
        caption.length > CAPTION_MAX -> "caption is longer than $CAPTION_MAX characters"
        isReference(caption) -> "caption is a resource reference; write the text itself"
        !isText(caption) -> "caption has characters outside A-Z a-z 0-9 space . & + ' -"
        caption.first() == ' ' || caption.last() == ' ' -> "caption starts or ends with a space"
        else -> {
            val folded = fold(caption)
            RESERVED_ANYWHERE.firstOrNull { it in folded }?.let { "caption claims endorsement ('$it')" }
        }
    }

    fun cleanLabel(s: String?, fallback: String): String {
        if (s == null) return fallback
        val b = StringBuilder(minOf(s.length, 48))
        var space = true; var i = 0
        while (i < s.length) {
            val c = s[i]
            val t = Character.getType(c)
            val blank = c == ' ' || Character.isISOControl(c) || Character.isWhitespace(c) || t == Character.FORMAT.toInt()
                || t == Character.LINE_SEPARATOR.toInt() || t == Character.PARAGRAPH_SEPARATOR.toInt() || t == Character.SPACE_SEPARATOR.toInt()
            if (blank) { if (!space) b.append(' '); space = true; i++; continue }
            val pair = Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])
            if (b.length + (if (pair) 2 else 1) > 40) break
            b.append(c)
            if (pair) b.append(s[++i])
            space = false; i++
        }
        return b.toString().trim().ifEmpty { fallback }
    }

    fun isReference(value: String): Boolean = value.startsWith("@") || value.startsWith("?")

    fun fold(s: String?): String {
        if (s == null) return ""
        return buildString(s.length) {
            for (ch in s) {
                val c = ch.lowercaseChar()
                if (c in 'a'..'z' || c in '0'..'9') append(c)
            }
        }
    }

    fun isReserved(folded: String, uiNames: Set<String>): Boolean =
        folded.isEmpty() || RESERVED_ANYWHERE.any { it in folded } || folded.startsWith(RESERVED_PREFIX)
            || folded in RESERVED_EXACT || folded in uiNames

    fun isTaken(folded: String, pkg: String, names: Map<String, Set<String>>): Boolean =
        names[folded]?.any { it != pkg } == true

    fun parseAccent(s: String?): Int {
        if (s == null || (s.length != 7 && s.length != 9) || s[0] != '#') return 0
        val hex = s.substring(1)
        return if (!isHex(hex, false)) 0 else 0xFF000000.toInt() or hex.substring(hex.length - 6).toInt(16)
    }

    fun isText(s: String): Boolean = s.all { c ->
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == ' ' || c in TEXT_PUNCTUATION
    }

    fun isDigits(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }

    fun isHex(s: String, lowerOnly: Boolean): Boolean =
        s.isNotEmpty() && s.all { c -> c in '0'..'9' || c in 'a'..'f' || (!lowerOnly && c in 'A'..'F') }

    fun isPackageName(s: String?): Boolean {
        if (s.isNullOrEmpty() || s.length > 255) return false
        var segments = 0; var i = 0
        while (i < s.length) {
            if (s[i] !in 'A'..'Z' && s[i] !in 'a'..'z') return false
            i++
            while (i < s.length && s[i] != '.') {
                val c = s[i]
                if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c != '_') return false
                i++
            }
            segments++
            if (i < s.length) { i++; if (i == s.length) return false } else break
        }
        return segments >= 2
    }

    fun isDigest(s: String?): Boolean = s != null && s.length == 64 && isHex(s, true)
    fun isFolded(s: String?): Boolean = !s.isNullOrEmpty() && s.length <= LABEL_MAX && s.all { it in 'a'..'z' || it in '0'..'9' }

    fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt()
            out[i * 2] = digits[(v shr 4) and 0xF]; out[i * 2 + 1] = digits[v and 0xF]
        }
        return String(out)
    }

    fun shortDigest(digest: String): String = grouped(if (digest.length >= 12) digest.substring(0, 12) else digest, 3)
    fun longDigest(digest: String): String = grouped(digest, 8)

    private fun grouped(hex: String, groupsPerLine: Int): String = buildString(hex.length + hex.length / 4 + 2) {
        var i = 0
        while (i < hex.length) {
            if (i > 0) append(if ((i / 4) % groupsPerLine == 0) '\n' else ' ')
            append(hex, i, minOf(hex.length, i + 4))
            i += 4
        }
    }

    @Suppress("DEPRECATION")
    @Throws(Exception::class)
    fun digest(pm: PackageManager, pkg: String): String {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?: throw CardException("package has no signing certificate")
            if (info.hasMultipleSigners()) throw CardException("package has more than one signer")
            info.apkContentsSigners
        } else pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        if (sigs == null || sigs.size != 1) throw CardException("package has ${sigs?.size ?: 0} signing certificates, expected one")
        return hex(MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray()))
    }

    fun storeFile(ctx: Context): File = File(ctx.filesDir, STORE_FILE)

    fun load(file: File): MutableMap<String, Record> {
        if (!file.exists()) return TreeMap()
        val text = try { String(AtomicFile(file).readFully(), StandardCharsets.UTF_8) }
        catch (e: IOException) { Log.w(TAG, "cannot read ${file.name}: $e"); return TreeMap() }
        return decode(text) ?: run {
            Log.w(TAG, "${file.name} is not valid; moved to $STORE_FILE.bad")
            quarantine(file); TreeMap()
        }
    }

    fun save(file: File, records: Map<String, Record>): Boolean {
        val af = AtomicFile(file); var out: FileOutputStream? = null
        return try {
            out = af.startWrite(); out.write(encode(records).toByteArray(StandardCharsets.UTF_8)); af.finishWrite(out); true
        } catch (e: IOException) {
            Log.w(TAG, "cannot write ${file.name}: $e"); out?.let(af::failWrite); false
        }
    }

    fun decide(file: File, card: Card, show: Boolean): Boolean {
        val records = load(file)
        val old = records[card.pkg]
        val now = System.currentTimeMillis()
        val firstSeen = if (old != null && old.digest == card.digest) old.firstSeen else now
        records[card.pkg] = Record(card.pkg, card.digest, fold(card.label), if (show) DECISION_SHOW else DECISION_HIDE, firstSeen, now)
        return save(file, records)
    }

    fun quarantine(file: File): Boolean {
        val bad = File(file.parentFile, "${file.name}.bad")
        if (bad.exists() && !bad.delete()) return false
        return file.renameTo(bad) || file.delete()
    }

    fun decode(text: String?): MutableMap<String, Record>? {
        if (text == null || text.length > 64 * 1024) return null
        val lines = text.split('\n')
        if (lines.size < 2 || lines[0] != HEADER) return null
        var last = lines.size - 1
        if (lines[last].isEmpty()) last--
        if (last < 1 || lines[last] != FOOTER || last - 1 > MAX_RECORDS) return null
        val out = TreeMap<String, Record>()
        for (i in 1 until last) {
            var line = lines[i]
            if (i < last - 1) { if (!line.endsWith(",")) return null; line = line.dropLast(1) }
            val r = decodeRecord(line) ?: return null
            if (r.pkg in out) return null
            out[r.pkg] = r
        }
        return out
    }

    fun decodeRecord(line: String): Record? {
        var at = 0
        fun take(lit: String): Boolean = if (line.startsWith(lit, at)) { at += lit.length; true } else false
        fun until(stop: Char): String? { val end = line.indexOf(stop, at); if (end < 0) return null; return line.substring(at, end).also { at = end } }
        if (!take(F_PACKAGE)) return null
        val pkg = until('"')?.takeIf(::isPackageName) ?: return null
        if (!take(F_DIGEST)) return null
        val digest = until('"')?.takeIf(::isDigest) ?: return null
        if (!take(F_LABEL)) return null
        val label = until('"')?.takeIf(::isFolded) ?: return null
        if (!take(F_DECISION)) return null
        val decision = until('"')?.takeIf { it == DECISION_SHOW || it == DECISION_HIDE } ?: return null
        if (!take(F_FIRST_SEEN)) return null
        val firstSeen = until(',')?.takeIf { it.length <= 18 && isDigits(it) } ?: return null
        if (!take(F_DECIDED_AT)) return null
        val decidedAt = until('}')?.takeIf { it.length <= 18 && isDigits(it) } ?: return null
        if (!take("}") || at != line.length) return null
        return Record(pkg, digest, label, decision, firstSeen.toLong(), decidedAt.toLong())
    }

    fun encode(records: Map<String, Record>): String {
        val list = records.values.let { v ->
            if (v.size > MAX_RECORDS) v.sortedByDescending { it.decidedAt }.take(MAX_RECORDS) else v.toList()
        }.sortedBy { it.pkg }
        return buildString {
            append(HEADER).append('\n')
            list.forEachIndexed { i, r ->
                require(isPackageName(r.pkg) && isDigest(r.digest) && isFolded(r.label)
                    && (r.decision == DECISION_SHOW || r.decision == DECISION_HIDE)
                    && r.firstSeen >= 0 && r.decidedAt >= 0) { "record for ${r.pkg} is not valid" }
                append(F_PACKAGE).append(r.pkg).append(F_DIGEST).append(r.digest).append(F_LABEL).append(r.label)
                    .append(F_DECISION).append(r.decision).append(F_FIRST_SEEN).append(r.firstSeen)
                    .append(F_DECIDED_AT).append(r.decidedAt).append('}')
                if (i < list.lastIndex) append(',')
                append('\n')
            }
            append(FOOTER).append('\n')
        }
    }

    fun englishUiNames(): Set<String> =
        setOf("Home", "Settings", "Inputs", "Wi-Fi", "Live TV", "Default home", "Clock").mapTo(HashSet(), ::fold)

    private var selfChecked = false

    fun selfCheck() {
        if (selfChecked) return
        selfChecked = true
        val bad = ArrayList<String>()
        if (checkLabel("Retro") != null) bad.add("label Retro rejected")
        if (checkLabel("Verified\u202E") == null) bad.add("control character accepted")
        if (checkCaption("NES games") != null) bad.add("caption rejected")
        if (parseAccent("#E8A33D") != 0xFFE8A33D.toInt() || parseAccent("#ffe8a33d") != 0xFFE8A33D.toInt()) bad.add("accent")
        if ("livetv" != fold("Live TV") || !isReserved("hdmi2", englishUiNames())) bad.add("fold or reserved")
        if ("Netflix" != cleanLabel("Netflix\u202E\n", "x")) bad.add("cleanLabel")
        if (!isPackageName("io.example.a") || isPackageName("example")) bad.add("package name")
        val one = TreeMap<String, Record>().apply { put("io.example.a", Record("io.example.a", hex(ByteArray(32)), "a", DECISION_SHOW, 1, 2)) }
        val back = decode(encode(one))
        if (back == null || back.size != 1 || back["io.example.a"]?.decidedAt != 2L) bad.add("store round trip")
        if (decode("{}") != null) bad.add("bad store accepted")
        Log.w(TAG, if (bad.isEmpty()) "self-check ok" else "self-check FAILED: $bad")
    }
}
