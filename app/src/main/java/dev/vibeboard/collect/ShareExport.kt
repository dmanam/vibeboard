// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import java.io.Reader
import java.io.StringReader
import java.math.BigDecimal
import java.math.MathContext

/**
 * The share export: what a person may send to the developer from "Your data and privacy" (docs/vibeboard-collect-schema.md, "The share export").
 *
 * It is built FROM the normal export by an allowlist, not by removing what looks private. [build] reads the document that [CollectCodec] writes and
 * writes a new one that holds only what the rules below let through; every field, row, counter, setting or section that is not on the list is left out and
 * counted ([Result.dropped]). A field added to the normal export later is therefore left out until someone adds it here on purpose.
 *
 * What passes (numbers only): the counters whose names are on [ShareAllowlist], the touch statistics of the keys (landing offsets summed over the weeks and
 * the speeds, confusion, the race table, near-edge counts, histograms), the key geometry in units of the key pitch (never in pixels), the stopwatch
 * statistics, numeric header fields of the decision learners, and the settings' switches, numbers and choices. What never passes: any string that is not
 * on a closed list, the device maker and model, pixel sizes, the geometry signature, the sampled taps, the word-shape logs, the swipe and backspace logs, the
 * ring of timed events, the battery block, the personal store's numbers, the keys of text settings, every time finer than a week.
 *
 * The file carries a random install identifier ([ShareId]) that the person can reset, the ISO week of the export, the Android version (API level) and a
 * coarse screen class ([screenClass]).
 *
 * [verify] checks a finished share document against the same rules; the screen runs it on the exact text before it is shown or handed to the share sheet,
 * and the text is never used when it finds anything.
 */
object ShareExport {
    const val SCHEMA = 1
    const val KIND = "vibeboard-share"

    /** what the builder needs from the phone; every value is checked again by [build] */
    class Env(
        val installId: String,
        val week: Int,
        val sdk: Int,
        val screenClass: String,
        val appVersion: String,
        val build: Int,
        val choices: Map<String, SettingsBlock.Choice>,
    )

    /** [dropped]: items of the normal export that are not on the allowlist (fields, rows, counters, settings, sections); [groups]: where they were, in fixed words */
    class Result(val text: String, val dropped: Int, val groups: List<String>, val counts: Map<String, Int>, val violations: Int) {
        val ok: Boolean get() = violations == 0 && text.isNotEmpty()
    }

    /** the coarse screen class from the smallest width in dp: small under 360, phone under 600, tablet from 600 */
    fun screenClass(smallestWidthDp: Int): String = when { smallestWidthDp < 360 -> "small"; smallestWidthDp < 600 -> "phone"; else -> "tablet" }

    // ---- the rules (shared by build and verify)

    private val HEX_ID = Regex("[0-9a-f]{16}")
    private val VERSION = Regex("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(-[a-z0-9.]{1,16})?")
    private const val NUM = "-?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?|-?Infinity|NaN"
    private val NUM_LIST = Regex("(?:$NUM)(?:[,:; ]\\s*(?:$NUM))*")
    private val CODE = Regex("-?\\d{1,7}")
    private val SETTING_KEY = Regex("[a-z][a-z0-9_]{0,63}")

    /** the header fields with numbers (the value is a number or a list of numbers) */
    private val HEADER_NUMERIC = Regex(
        "quiet|learned_corrections_(?:automatic|offered|undone)|key_decision_versions?|key_gamma_custom|key_gamma_in_effect|key_table_first_age_edges|key_touch_tail|" +
            "learn_gamma_(?:balanced|free|protected|on|tail_balanced|tail_free|tail_protected)|learner_gamma|learner_gamma_(?:counts|resets|seeded)|" +
            "learner_word\\d{1,2}_(?:applied|counts|defaults|estimate|evidence|review)|learner_word_resets|mix_margin_in_effect|mix_weights_custom|mix_weights_in_effect|" +
            "compare_modes|compare_modes_(?:cap|gamma|learn|seeded)")
    private const val CFG = "protected_gauss|protected_tail|balanced5_gauss|balanced5_tail|balanced6_gauss|balanced6_tail|free_gauss|free_tail"
    /** header fields whose value is one of a closed set of identifiers */
    private val HEADER_CLOSED: Map<String, Set<String>> = mapOf(
        "key_gamma_source" to setOf("learned", "default", "custom", "seeded", "none"),
        "learner_mode" to setOf("shadow", "live"),
        "compare_modes_acting" to (CFG.split("|") + "none").toSet(),
    )

    /** names of the keys that are not a single character */
    private val KEY_NAMES = setOf("space", "apostrophe", "comma", "period", "backspace", "enter", "shift", "symbols", "other")
    /** the layouts that are named in a share; any other (a language layout, a custom layout whose name a person chose) reads "other" */
    private val LAYOUTS = setOf("qwerty", "qwertz", "azerty", "swiftkey", "dvorak", "colemak", "colemak_dh", "workman", "pcqwerty", "bepo", "halmak")
    private val HIST_NAMES = setOf("duration_ms", "interval_ms", "major_p", "minor_p", "orientation_rad", "pressure")
    private val SETTING_TYPES = setOf("bool", "int", "long", "float", "choice")
    /** the largest size of a numeric setting that is shared: a larger one may be a time stamp or an id (a day number or a count is far below it) */
    private const val SETTING_MAX = 1_000_000.0

    private fun headerOk(name: String, v: Any?): Boolean {
        if (v !is String || v.length > 4000) return false
        HEADER_CLOSED[name]?.let { set -> return v.split(",").all { it in set } }
        return HEADER_NUMERIC.matches(name) && NUM_LIST.matches(v)
    }

    private fun keyNameOk(name: String): Boolean {
        if (name in KEY_NAMES) return true
        if (name.isEmpty() || name.codePointCount(0, name.length) != 1) return false
        return Character.isLetterOrDigit(name.codePointAt(0))
    }

    private fun isNum(v: Any?): Boolean = (v is Long || v is Double || v is Int) && (v !is Double || v.isFinite())
    private fun isNumOrNull(v: Any?): Boolean = v == null || isNum(v)
    private fun num(v: Any?): Double = (v as Number).toDouble()
    private fun numericRow(v: Any?, min: Int, max: Int): Boolean = v is List<*> && v.size in min..max && v.all { isNumOrNull(it) }

    private fun settingOk(m: Map<*, *>, choices: Map<String, SettingsBlock.Choice>): Boolean {
        val key = m["key"] as? String ?: return false
        val type = m["type"] as? String ?: return false
        if (!SETTING_KEY.matches(key) || type !in SETTING_TYPES) return false
        if (m.keys.any { it !in setOf("key", "type", "value", "default", "changed") }) return false
        fun valueOk(v: Any?, nullOk: Boolean): Boolean {
            if (v == null) return nullOk
            return when (type) {
                "choice" -> v is String && choices[key]?.values?.contains(v) == true
                "bool" -> isNum(v) && (num(v) == 0.0 || num(v) == 1.0)
                else -> isNum(v) && Math.abs(num(v)) <= SETTING_MAX
            }
        }
        val ch = m["changed"]
        return valueOk(m["value"], false) && valueOk(m["default"], true) && (ch == null || (isNum(ch) && (num(ch) == 0.0 || num(ch) == 1.0)))
    }

    private fun histOk(m: Map<*, *>): Boolean {
        if (m["name"] !in HIST_NAMES) return false
        if (m.keys.any { it !in setOf("profile", "name", "side", "lo", "width", "zero_bin", "bins") }) return false
        val bins = m["bins"]
        return isNum(m["profile"]) && isNum(m["side"]) && isNumOrNull(m["lo"]) && isNumOrNull(m["width"]) && isNumOrNull(m["zero_bin"]) && numericRow(bins, 0, 400)
    }

    // ---- building

    private class Acc {
        var dropped = 0
        val groups = LinkedHashSet<String>()
        private val fields = HashSet<String>()
        val counts = LinkedHashMap<String, Int>()
        /** a named field that is not on the list: counted once per section and name (labels are fixed words, never the input's name) */
        fun dropField(group: String, name: String) { if (fields.add("$group/$name")) { dropped++; groups.add(group) } }
        fun dropItems(group: String, n: Int = 1) { if (n > 0) { dropped += n; groups.add(group) } }
        fun kept(group: String, n: Int) { counts[group] = (counts[group] ?: 0) + n }
    }

    /** Builds the share document from the normal export read from [normal]. Never throws for a malformed input: the result then has [Result.violations] above 0 and no text. */
    fun build(normal: Reader, env: Env): Result {
        val acc = Acc()
        val sections = LinkedHashMap<String, String>()
        val headerEntries = ArrayList<String>()
        var source = 0
        try {
            val p = CollectCodec.Pull(normal)

            p.obj { name ->
                when (name) {
                    "schema" -> source = p.int()
                    "kind" -> p.skip()
                    "keys" -> sections["keys"] = keys(p.any(), acc)
                    "profiles" -> sections["profiles"] = profiles(p.any(), acc)
                    "touch" -> sections["touch"] = touch(p, acc, env.choices)
                    "timing" -> sections["timing"] = timing(p, acc)
                    "settings" -> sections["settings"] = settings(p.any(), acc, env.choices)
                    "tuning" -> { p.skip(); acc.dropField("tuning", "all") }
                    "battery" -> { p.skip(); acc.dropField("battery", "all") }
                    else -> header(name, p, headerEntries, acc)
                }
            }
        } catch (_: Throwable) {
            return Result("", acc.dropped, acc.groups.toList(), acc.counts, 1)
        }
        val header = headerEntries.joinToString(",\n", "{\n", "\n}")
        val id = if (HEX_ID.matches(env.installId)) env.installId else return Result("", acc.dropped, acc.groups.toList(), acc.counts, 1)
        val version = if (VERSION.matches(env.appVersion)) env.appVersion else "unknown"
        val sb = StringBuilder(64 * 1024)
        sb.append("{\n")
        sb.append("\"kind\":").append(q(KIND)).append(",\"share_schema\":").append(SCHEMA).append(",\"source_schema\":").append(source).append(",\n")
        sb.append("\"install_id\":").append(q(id)).append(",\"app_version\":").append(q(version)).append(",\"build\":").append(env.build.coerceIn(0, 10_000_000))
            .append(",\"android_sdk\":").append(env.sdk.coerceIn(0, 999)).append(",\"screen_class\":").append(q(if (env.screenClass in SCREEN_CLASSES) env.screenClass else "phone"))
            .append(",\"exported_week\":").append(env.week.coerceIn(0, 999_999)).append(",\n")
        sb.append("\"dropped\":").append(acc.dropped).append(",\"dropped_in\":").append(acc.groups.joinToString(",", "[", "]") { q(it) }).append(",\n")
        sb.append("\"header\":").append(header)
        for ((k, v) in sections) sb.append(",\n").append(q(k)).append(":").append(v)
        sb.append("\n}\n")
        val text = sb.toString()
        val violations = verify(text, env.choices)
        return Result(if (violations == 0) text else "", acc.dropped, acc.groups.toList(), acc.counts, violations)
    }

    fun build(normalText: String, env: Env): Result = build(StringReader(normalText), env)

    private val SCREEN_CLASSES = setOf("small", "phone", "tablet")

    private fun header(name: String, p: CollectCodec.Pull, entries: MutableList<String>, acc: Acc) {
        val known = HEADER_CLOSED.containsKey(name) || HEADER_NUMERIC.matches(name)
        if (!known) { p.skip(); acc.dropField("header", name); return }
        val v = p.any()
        if (!headerOk(name, v)) { acc.dropField("header", name); return }
        entries.add(q(name) + ":" + q(v as String))
        acc.kept("header", 1)
    }

    private fun keys(v: Any?, acc: Acc): String {
        val sb = StringBuilder("{")
        var n = 0
        val m = v as? Map<*, *>
        if (m == null) { acc.dropField("keys", "all"); return "{}" }
        for ((c, name) in m) {
            if (c is String && CODE.matches(c) && name is String && keyNameOk(name)) { if (n++ > 0) sb.append(','); sb.append(q(c)).append(':').append(q(name)) }
            else acc.dropItems("keys")
        }
        acc.kept("keys", n)
        return sb.append('}').toString()
    }

    private fun profiles(v: Any?, acc: Acc): String {
        val list = v as? List<*>
        if (list == null) { acc.dropField("profiles", "all"); return "[]" }
        val sb = StringBuilder("[")
        var n = 0
        for (item in list) {
            val m = item as? Map<*, *>
            if (m == null) { acc.dropItems("profiles"); continue }
            val id = m["id"]; val pitch = m["pitch_px"]
            if (!isNum(id) || !isNum(pitch) || num(pitch) <= 0.0) { acc.dropItems("profiles"); continue }
            val pt = num(pitch)
            val keep = setOf("id", "landscape", "one_handed", "split", "floating", "number_row", "layout", "key_table", "hit_offsets")
            for (k in m.keys) if (k !in keep) acc.dropField("profiles", k.toString())
            fun small(name: String, max: Int = 5): Int { val x = m[name]; return if (isNum(x) && num(x) in 0.0..max.toDouble()) num(x).toInt() else 0 }
            val layout = (m["layout"] as? String)?.takeIf { it in LAYOUTS } ?: "other"
            if (n++ > 0) sb.append(",\n")
            sb.append("{\"id\":").append(num(id).toInt().coerceIn(0, 999)).append(",\"landscape\":").append(small("landscape", 1)).append(",\"one_handed\":").append(small("one_handed"))
                .append(",\"split\":").append(small("split", 1)).append(",\"floating\":").append(small("floating", 1)).append(",\"number_row\":").append(small("number_row", 1))
                .append(",\"layout\":").append(q(layout))
            // geometry in units of the key pitch: the printed layout, not the size of the screen
            sb.append(",\"key_fields\":[\"code\",\"cx_p\",\"cy_p\",\"width_p\",\"height_p\"],\"key_table\":[")
            var r = 0
            for (row in (m["key_table"] as? List<*>) ?: emptyList<Any?>()) {
                if (!numericRow(row, 5, 5) || (row as List<*>).any { it == null }) { acc.dropItems("profiles"); continue }
                val x = row.map { num(it) }
                if (r++ > 0) sb.append(',')
                sb.append('[').append(x[0].toInt()).append(',').append(fix(x[1] / pt)).append(',').append(fix(x[2] / pt)).append(',').append(fix(x[3] / pt)).append(',').append(fix(x[4] / pt)).append(']')
            }
            sb.append("],\"hit_fields\":[\"code\",\"offset_x_p\",\"offset_y_p\",\"n\",\"space_edge_p\"],\"hit_offsets\":[")
            r = 0
            for (row in (m["hit_offsets"] as? List<*>) ?: emptyList<Any?>()) {
                if (!numericRow(row, 5, 5) || (row as List<*>).take(4).any { it == null }) { acc.dropItems("profiles"); continue }
                val x = row.map { if (it == null) Double.NaN else num(it) }
                if (r++ > 0) sb.append(',')
                sb.append('[').append(x[0].toInt()).append(',').append(fix(x[1] / pt)).append(',').append(fix(x[2] / pt)).append(',').append(x[3].toLong()).append(',').append(fix(x[4] / pt)).append(']')
            }
            sb.append("]}")
        }
        acc.kept("profiles", n)
        return sb.append("]").toString()
    }

    private fun touch(p: CollectCodec.Pull, acc: Acc, choices: Map<String, SettingsBlock.Choice>): String {
        val sb = StringBuilder("{")
        var n = 0
        fun member(name: String, text: String) { if (n++ > 0) sb.append(",\n"); sb.append(q(name)).append(':').append(text) }
        p.obj { name ->
            when (name) {
                "cells" -> member("cells", cells(p.any(), acc))
                "confusion" -> member("confusion", rows(p.any(), acc, "touch.confusion", 6, 6, "confusion"))
                "race" -> {
                    val m = p.any() as? Map<*, *>
                    val edges = m?.get("gap_edges_ms")
                    if (m == null || !numericRow(edges, 0, 100)) { acc.dropField("touch.race", "all") }
                    else member("race", "{\"gap_edges_ms\":" + numList(edges as List<*>) + ",\"rows\":" + rows(m["rows"], acc, "touch.race", 9, 9, "race") + "}")
                }
                "near_edge" -> {
                    val m = p.any() as? Map<*, *>
                    if (m == null) acc.dropField("touch.near_edge", "all")
                    else member("near_edge", "{\"fields\":" + NearEdge.FIELDS.joinToString(",", "[", "]") { q(it) } + ",\"rows\":" + rows(m["rows"], acc, "touch.near_edge", 9, 9, "near_edge") + "}")
                }
                "counters" -> member("counters", counters(p.any(), acc))
                "histograms" -> member("histograms", histograms(p.any(), acc))
                "sample", "sample_space" -> { p.skip(); acc.dropField("touch.samples", name) }
                else -> { p.skip(); acc.dropField("touch.other", name) }
            }
        }
        return sb.append("}").toString()
    }


    private fun numList(l: List<*>): String = l.joinToString(",", "[", "]") { if (it == null) "null" else numStr(num(it)) }

    private fun rows(v: Any?, acc: Acc, group: String, min: Int, max: Int, keptName: String): String {
        val list = v as? List<*>
        if (list == null) { acc.dropField(group, "rows"); return "[]" }
        val sb = StringBuilder("[")
        var n = 0
        for (row in list) {
            if (!numericRow(row, min, max)) { acc.dropItems(group); continue }
            if (n++ > 0) sb.append(",\n")
            sb.append(numList(row as List<*>))
        }
        acc.kept(keptName, n)
        return sb.append("]").toString()
    }

    /**
     * The landing statistics of the keys, summed over the weeks and the speeds: one row per profile, tier, key and context. (Every column is a count or a sum, so
     * the sum over weeks is exact. The weeks are gone from these rows, which also keeps the file small.)
     */
    private fun cells(v: Any?, acc: Acc): String {
        val list = v as? List<*>
        if (list == null) { acc.dropField("touch.cells", "rows"); return "[]" }
        val width = CollectCodec.CELL_FIELDS.size
        val sums = java.util.TreeMap<List<Int>, DoubleArray>(Comparator { a, b -> for (i in a.indices) { val c = a[i].compareTo(b[i]); if (c != 0) return@Comparator c }; 0 })
        for (row in list) {
            if (!numericRow(row, 6 + width, 6 + width) || (row as List<*>).any { it == null }) { acc.dropItems("touch.cells"); continue }
            val x = row.map { num(it) }
            val key = listOf(x[0].toInt(), x[2].toInt(), x[3].toInt(), x[4].toInt())
            val s = sums.getOrPut(key) { DoubleArray(width) }
            for (i in 0 until width) s[i] += x[6 + i]
        }
        val sb = StringBuilder("{\"fields\":").append(listOf("profile", "tier", "target", "ctx").plus(CollectCodec.CELL_FIELDS).joinToString(",", "[", "]") { q(it) }).append(",\"rows\":[")
        var n = 0
        for ((k, s) in sums) {
            if (n++ > 0) sb.append(",\n")
            sb.append('[').append(k.joinToString(","))
            for (d in s) sb.append(',').append(sig(d))
            sb.append(']')
        }
        acc.kept("cells", n)
        return sb.append("]}").toString()
    }

    private fun counters(v: Any?, acc: Acc): String {
        val list = v as? List<*>
        if (list == null) { acc.dropField("touch.counters", "rows"); return "[]" }
        val sb = StringBuilder("[")
        var n = 0
        for (row in list) {
            val r = row as? List<*>
            if (r == null || r.size != 3 || !isNum(r[0]) || r[1] !is String || !isNum(r[2]) || !ShareAllowlist.counterAllowed(r[1] as String)) { acc.dropItems("touch.counters"); continue }
            if (n++ > 0) sb.append(",\n")
            sb.append('[').append(num(r[0]).toInt()).append(',').append(q(r[1] as String)).append(',').append(num(r[2]).toLong()).append(']')
        }
        acc.kept("counters", n)
        return sb.append("]").toString()
    }

    private fun histograms(v: Any?, acc: Acc): String {
        val list = v as? List<*>
        if (list == null) { acc.dropField("touch.histograms", "rows"); return "[]" }
        val sb = StringBuilder("[")
        var n = 0
        for (h in list) {
            val m = h as? Map<*, *>
            if (m == null || !histOk(m)) { acc.dropItems("touch.histograms"); continue }
            if (n++ > 0) sb.append(",\n")
            sb.append("{\"profile\":").append(num(m["profile"]).toInt()).append(",\"name\":").append(q(m["name"] as String)).append(",\"side\":").append(num(m["side"]).toInt())
                .append(",\"lo\":").append(m["lo"]?.let { numStr(num(it)) } ?: "null").append(",\"width\":").append(m["width"]?.let { numStr(num(it)) } ?: "null")
                .append(",\"zero_bin\":").append(m["zero_bin"]?.let { num(it).toInt() } ?: 0).append(",\"bins\":").append(numList(m["bins"] as List<*>)).append('}')
        }
        acc.kept("histograms", n)
        return sb.append("]").toString()
    }

    private fun timing(p: CollectCodec.Pull, acc: Acc): String {
        val sb = StringBuilder()
        val consts = ArrayList<String>()
        var n = 0
        p.obj { name ->
            if (name == "bin_min_ms" || name == "bins_per_octave") { val x = p.any(); if (isNum(x)) consts.add(q(name) + ":" + numStr(num(x))) else acc.dropField("timing", name); return@obj }
            if (name != "stages") { p.skip(); acc.dropField("timing", name); return@obj }
            val m = p.any() as? Map<*, *>
            if (m == null) { acc.dropField("timing", name); return@obj }
            for ((stage, st) in m) {
                val s = st as? Map<*, *>
                val ok = stage is String && ShareAllowlist.stageAllowed(stage) && s != null && isNum(s["count"]) && isNum(s["sum_ms"]) && isNum(s["sum_n"]) && numericRow(s["bins"], 0, 400)
                if (!ok) { acc.dropItems("timing"); continue }
                s!!
                if (n++ > 0) sb.append(",\n")
                sb.append(q(stage as String)).append(":{\"count\":").append(num(s["count"]).toLong()).append(",\"sum_ms\":").append(sig(num(s["sum_ms"]))).append(",\"sum_n\":").append(num(s["sum_n"]).toLong())
                    .append(",\"bins\":").append(numList(s["bins"] as List<*>)).append('}')
            }
        }
        acc.kept("timing", n)
        return "{\"stages\":{" + sb + "}" + consts.joinToString("") { "," + it } + "}"
    }

    private fun settings(v: Any?, acc: Acc, choices: Map<String, SettingsBlock.Choice>): String {
        val m = v as? Map<*, *>
        if (m == null) { acc.dropField("settings", "all"); return "{\"entries\":[]}" }
        for (k in m.keys) if (k != "entries" && k != "version") acc.dropField("settings", k.toString())
        val entries = m["entries"] as? List<*> ?: emptyList<Any?>()
        val sb = StringBuilder("{\"entries\":[")
        var n = 0
        for (e in entries) {
            val em = e as? Map<*, *>
            if (em == null || !settingOk(em, choices)) { acc.dropItems("settings"); continue }
            if (n++ > 0) sb.append(",\n")
            sb.append("{\"key\":").append(q(em["key"] as String)).append(",\"type\":").append(q(em["type"] as String)).append(",\"value\":").append(settingValue(em["value"]))
                .append(",\"default\":").append(settingValue(em["default"])).append(",\"changed\":").append(em["changed"]?.let { num(it).toInt() } ?: "null").append('}')
        }
        acc.kept("settings", n)
        return sb.append("]}").toString()
    }

    private fun settingValue(v: Any?): String = when (v) { null -> "null"; is String -> q(v); else -> numStr(num(v)) }

    // ---- verifying a finished document

    private val TOP = setOf("kind", "share_schema", "source_schema", "install_id", "app_version", "build", "android_sdk", "screen_class", "exported_week", "dropped", "dropped_in",
        "header", "keys", "profiles", "touch", "timing", "settings")

    /**
     * The number of things in the share document [text] that are not on the allowlist (0: it passes). Unknown members, a string that is not on a closed list,
     * a counter or stage name that is not on [ShareAllowlist], a setting outside its rules, anything that is not a number where only numbers are allowed.
     */
    fun verify(text: String, choices: Map<String, SettingsBlock.Choice>): Int {
        val root = try { CollectCodec.Pull(StringReader(text)).any() as? Map<*, *> } catch (_: Throwable) { null } ?: return 1
        var bad = 0
        fun fail() { bad++ }
        for (k in root.keys) if (k !in TOP) fail()
        if (root["kind"] != KIND) fail()
        if (root["share_schema"] != SCHEMA.toLong()) fail()
        if (!isNum(root["source_schema"]) || !isNum(root["build"]) || !isNum(root["android_sdk"]) || !isNum(root["exported_week"]) || !isNum(root["dropped"])) fail()
        if ((root["install_id"] as? String)?.let { HEX_ID.matches(it) } != true) fail()
        if ((root["app_version"] as? String)?.let { VERSION.matches(it) || it == "unknown" } != true) fail()
        if ((root["screen_class"] as? String) !in SCREEN_CLASSES) fail()
        val dropIn = root["dropped_in"] as? List<*>
        if (dropIn == null || dropIn.any { it !is String || it !in GROUP_LABELS }) fail()
        (root["header"] as? Map<*, *>)?.let { for ((k, v) in it) if (k !is String || !headerOk(k, v)) fail() } ?: fail()
        (root["keys"] as? Map<*, *>)?.let { for ((k, v) in it) if (k !is String || !CODE.matches(k) || v !is String || !keyNameOk(v)) fail() }
        (root["profiles"] as? List<*>)?.let { for (pr in it) bad += profileViolations(pr) }
        (root["touch"] as? Map<*, *>)?.let { bad += touchViolations(it) }
        (root["timing"] as? Map<*, *>)?.let { t ->
            for ((k, v) in t) {
                if ((k == "bin_min_ms" || k == "bins_per_octave") && isNum(v)) continue
                if (k != "stages" || v !is Map<*, *>) { fail(); continue }
                for ((stage, st) in v) {
                    val s = st as? Map<*, *>
                    if (stage !is String || !ShareAllowlist.stageAllowed(stage) || s == null || s.keys.any { it !in setOf("count", "sum_ms", "sum_n", "bins") } ||
                        !isNum(s["count"]) || !isNum(s["sum_ms"]) || !isNum(s["sum_n"]) || !numericRow(s["bins"], 0, 400)) fail()
                }
            }
        }
        (root["settings"] as? Map<*, *>)?.let { s ->
            for ((k, v) in s) {
                if (k != "entries" || v !is List<*>) { fail(); continue }
                for (e in v) if (e !is Map<*, *> || !settingOk(e, choices)) fail()
            }
        }
        return bad
    }

    private val GROUP_LABELS = setOf("header", "keys", "profiles", "tuning", "battery", "touch.samples", "touch.other", "touch.cells", "touch.confusion", "touch.race", "touch.near_edge",
        "touch.counters", "touch.histograms", "timing", "settings")

    private fun profileViolations(pr: Any?): Int {
        val m = pr as? Map<*, *> ?: return 1
        var bad = 0
        val allowed = setOf("id", "landscape", "one_handed", "split", "floating", "number_row", "layout", "key_fields", "key_table", "hit_fields", "hit_offsets")
        for (k in m.keys) if (k !in allowed) bad++
        for (k in listOf("id", "landscape", "one_handed", "split", "floating", "number_row")) if (!isNum(m[k])) bad++
        val layout = m["layout"]
        if (layout !is String || (layout != "other" && layout !in LAYOUTS)) bad++
        for (k in listOf("key_fields", "hit_fields")) if ((m[k] as? List<*>)?.all { it is String && Regex("[a-z_]{1,16}").matches(it) } != true) bad++
        for (k in listOf("key_table", "hit_offsets")) { val rows = m[k] as? List<*>; if (rows == null) bad++ else for (r in rows) if (!numericRow(r, 5, 5)) bad++ }
        return bad
    }

    private fun touchViolations(t: Map<*, *>): Int {
        var bad = 0
        for ((k, v) in t) {
            when (k) {
                "cells" -> { val m = v as? Map<*, *>; val rows = m?.get("rows") as? List<*>
                    if (m == null || rows == null || (m["fields"] as? List<*>)?.all { it is String && Regex("[a-z_]{1,16}").matches(it) } != true) bad++
                    else for (r in rows) if (!numericRow(r, 4 + CollectCodec.CELL_FIELDS.size, 4 + CollectCodec.CELL_FIELDS.size)) bad++ }
                "confusion" -> { val rows = v as? List<*>; if (rows == null) bad++ else for (r in rows) if (!numericRow(r, 6, 6)) bad++ }
                "race" -> { val m = v as? Map<*, *>; val rows = m?.get("rows") as? List<*>
                    if (m == null || rows == null || !numericRow(m["gap_edges_ms"], 0, 100)) bad++ else for (r in rows) if (!numericRow(r, 9, 9)) bad++ }
                "near_edge" -> { val m = v as? Map<*, *>; val rows = m?.get("rows") as? List<*>
                    if (m == null || rows == null) bad++ else for (r in rows) if (!numericRow(r, 9, 9)) bad++ }
                "counters" -> { val rows = v as? List<*>; if (rows == null) bad++ else for (r in rows) {
                    val l = r as? List<*>
                    if (l == null || l.size != 3 || !isNum(l[0]) || l[1] !is String || !ShareAllowlist.counterAllowed(l[1] as String) || !isNum(l[2])) bad++ } }
                "histograms" -> { val rows = v as? List<*>; if (rows == null) bad++ else for (h in rows) if (h !is Map<*, *> || !histOk(h)) bad++ }
                else -> bad++
            }
        }
        return bad
    }

    // ---- writing numbers and strings

    private fun q(s: String): String {
        val b = StringBuilder("\"")
        for (ch in s) when { ch == '"' -> b.append("\\\""); ch == '\\' -> b.append("\\\\"); ch < ' ' -> b.append("\\u%04x".format(ch.code)); else -> b.append(ch) }
        return b.append('"').toString()
    }

    /** a number as JSON: whole numbers as integers, others with at most 8 significant digits */
    fun numStr(v: Double): String = when {
        !v.isFinite() -> "null"
        v == Math.rint(v) && Math.abs(v) < 1e15 -> v.toLong().toString()
        else -> sig(v)
    }

    /** at most 7 significant digits (sums of offsets do not need the rest) */
    private fun sig(v: Double): String {
        if (!v.isFinite()) return "null"
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return v.toLong().toString()
        return BigDecimal(v).round(MathContext(7)).stripTrailingZeros().toString()
    }

    /** a geometry value in key pitches, three decimals */
    private fun fix(v: Double): String = if (v.isFinite()) BigDecimal(v).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() else "null"
}
