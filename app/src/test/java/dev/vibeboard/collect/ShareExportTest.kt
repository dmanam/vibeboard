// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.collect

import android.content.Intent
import android.os.Build
import helium314.keyboard.latin.settings.Settings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The share export (docs/vibeboard-collect-schema.md, "The share export"): an allowlist over the normal export. The tests plant marker strings in every place of
 * the normal export that can hold text, and assert that none of them is in the share export's bytes; and that a field or counter the allowlist does not know
 * stays out.
 */
@RunWith(RobolectricTestRunner::class)
class ShareExportTest {
    private val week = 202647
    private val id = "0123456789abcdef"
    private val markers = listOf("MARKERDEVICE", "MARKERPKG", "MARKERMETA", "MARKERLAYOUT", "MARKERSIG", "MARKERCOUNTER", "MARKERSTAGE", "MARKERHIST", "MARKERSTART", "MARKERSUB",
        "MARKERCUR", "MARKERTHEME", "MARKERUNLISTED", "MARKERSETTING", "MARKERKEY", "MARKERFIELD", "MARKERGAMMA", "MARKERMODE", "MARKERSRC", "MARKERPERSONAL", "MARKERHANDLE")
    private val typedWords = listOf("quizzicalmarkerword", "plinkoword")

    private fun env(choices: Map<String, SettingsBlock.Choice> = SettingsBlock.CHOICES) =
        ShareExport.Env(id, week, 34, "phone", "0.3.2-dev1", 202, choices)

    /** settings block of a phone whose text settings, free-text keys and time stamps hold markers */
    private fun settingsJson(): String {
        val all = HashMap<String, Any?>()
        all["additional_subtypes"] = "MARKERSUB"; all["custom_currency_key"] = "MARKERCUR"; all["vb_start_suggestion_1"] = "MARKERSTART"; all["vb_start_suggestion_2"] = "MARKERSTART"
        all["space_bar_text"] = "MARKERSETTING"; all["toolbar_custom_key_codes"] = "MARKERSETTING"; all["pinned_toolbar_keys"] = "MARKERSETTING"; all["icon_style"] = "MARKERSETTING"
        all[Settings.PREF_THEME_COLORS] = "MARKERTHEME"          // a choice setting holding a value that is not one of its choices
        all["MARKERUNLISTED_key"] = "MARKERUNLISTED"                // a stored key the code does not define: its name could be typed
        all["vb_collect_warn_last"] = 1_700_000_000_000L            // a time stamp, finer than a day
        all["vb_auto_i"] = false                                    // an ordinary switch
        all[Settings.PREF_THEME_STYLE] = "Rounded"                  // an ordinary choice
        return SettingsBlock.render(all, SettingsBlock.known() + mapOf("additional_subtypes" to "", "custom_currency_key" to "", "space_bar_text" to "", "toolbar_custom_key_codes" to "",
            "pinned_toolbar_keys" to "", "icon_style" to ""), SettingsBlock.CHOICES)
    }

    private fun normal(extraCounters: List<Pair<String, Long>> = emptyList(), meta: Map<String, String> = emptyMap(), plant: Boolean = true, taps: Int = 3000): String {
        val gen = SyntheticTyper(7)
        val table = listOf(KeyCell('a'.code, 108f, 210f, 108f, 140f), KeyCell('b'.code, 216f, 210f, 108f, 140f), KeyCell(0x1F600, 540f, 70f, 108f, 140f), KeyCell(0x0436, 650f, 70f, 108f, 140f))
        val g = KeyGeometry(Profile.of(false, 1080, 560, 108f, 140f, if (plant) "MARKERLAYOUT" else "qwerty", signature = if (plant) "MARKERSIG" else GeometrySignature.of(table)),
            table.associate { it.code to floatArrayOf(it.cx, it.cy, it.width, it.height) })
        val stats = StatsStore(Random(7))
        stats.profileId(g)
        if (plant) for (w in typedWords) gen.typeWord(stats, week, w)
        while (gen.totalTaps < taps) gen.typeWord(stats, week)
        stats.count(week, Counter.AC_FIRED, 3); stats.count(week, Counter.skipped(FieldClass.EMAIL), 2); stats.count(week, "words.exact", 40); stats.count(week, "kpos.field.dec.top.taps", 7)
        for ((n, v) in listOf("sc.5.words" to 120L, "sc.5.taps" to 600L, "sc.5.taps_labelled" to 580L, "sc.5.taps_wrong" to 17L, "sc.5.corr.decoder" to 9L, "sc.5.restored.decoder" to 2L, "sc.5.fix.later_typed" to 3L, "words.sub1" to 20L, "words.several" to 2L, "autocorrect.undone" to 4L, "chars_typed" to 700L, "backspaces" to 60L)) stats.count(week, n, v)
        for ((n, v) in extraCounters) stats.count(week, n, v)
        val timing = TimingLog { 20779L }
        for (i in 1..30) timing.record(if (i % 2 == 0) "suggest" else "store_load", i * 0.7f, i)
        if (plant) {
            stats.count(week, "app.MARKERPKG", 4); stats.count(week, "words.MARKERCOUNTER", 5); stats.count(week, "MARKERCOUNTER", 1)
            timing.record("MARKERSTAGE", 2f, 1)
            stats.hists[HistKey(0, "MARKERHIST", 0)] = longArrayOf(1, 2, 3)
        }
        val tuning = TuningLog { 20779L }
        val cands = listOf(TuningCandidate(120, 1, 0, 5, 0, true))
        for (i in 0 until 5) tuning.finish(tuning.begin(0, 5, cands), TuningOutcome(0, CommitKind.SPACE, false, false, false, listOf((if (plant) "MARKERSTAGE" else "suggest") to 1.5f)))
        val m = LinkedHashMap<String, String>()
        m["app_version"] = "dev.vibeboard.keyboard MARKERPKG 0.3.1"; m["device"] = "MARKERDEVICE Phone 9"; m["android_sdk"] = "34"
        if (plant) {
            m["marker_unknown_field"] = "MARKERMETA"; m["MARKERFIELD"] = "MARKERMETA"
            m["quiet"] = "MARKERMETA"; m["key_gamma_source"] = "MARKERSRC"; m["learner_mode"] = "MARKERMODE"; m["key_gamma_in_effect"] = "MARKERGAMMA"

        }
        m["learned_corrections_automatic"] = "4"; m["key_gamma_in_effect"] = if (plant) "MARKERGAMMA" else "1.170"
        m["learned_corrections_pairs"] = "12"; m["personal_store_entries"] = "321"
        m["key_gamma_source"] = if (plant) "MARKERSRC" else "learned"
        m["learn_gamma_free"] = "1.1,1.0,1.2,50,1,1.1,1,300,10,20,0,0,1,0"
        m["compare_modes_cap"] = "3.0,3.0,5.0,5.0,6.0,6.0,Infinity,Infinity"
        for ((k, v) in meta) m[k] = v
        return CollectCodec.toText(CollectData(stats, timing, tuning), m, settingsJson())
    }

    @Test fun markersInEveryFreeTextPlaceOfTheNormalExportNeverReachTheShare() {
        val text = normal()
        // the markers really are in the normal export (otherwise the test proves nothing)
        for (m in listOf("MARKERDEVICE", "MARKERPKG", "MARKERMETA", "MARKERLAYOUT", "MARKERSIG", "MARKERCOUNTER", "MARKERSTAGE", "MARKERHIST", "MARKERFIELD", "MARKERSRC"))
            assertTrue(text.contains(m), "planted but not in the normal export: $m")
        val r = ShareExport.build(text, env())
        assertTrue(r.ok, "violations ${r.violations}")
        val bytes = r.text.toByteArray(Charsets.UTF_8)
        val share = String(bytes, Charsets.UTF_8)
        for (m in markers) assertFalse(share.contains(m, ignoreCase = true), "marker in the share export: $m")
        for (w in typedWords) for (part in listOf(w, w.take(7), w.drop(5))) assertFalse(share.contains(part, ignoreCase = true), "typed text in the share export: $part")
        assertTrue(r.dropped > 10, "dropped ${r.dropped}")
        assertEquals(0, ShareExport.verify(r.text, SettingsBlock.CHOICES))
    }

    @Test fun anythingThatIsNotOnTheListIsLeftOutAndCounted() {
        val base = ShareExport.build(normal(plant = false), env())
        val more = ShareExport.build(normal(plant = false, extraCounters = listOf("zzz_new_feature.count" to 9L, "words.brand_new" to 2L, "prior.b9.new_thing" to 3L, "fnkey.taps" to 4L, "fnkey.shift.taps" to 5L, "fnkey.long_press.ms" to 6L), meta = mapOf("brand_new_header" to "12")), env())
        assertTrue(base.ok && more.ok)
        assertTrue(normal(plant = false, extraCounters = listOf("zzz_new_feature.count" to 9L)).contains("zzz_new_feature.count"))
        for (n in listOf("zzz_new_feature.count", "words.brand_new", "prior.b9.new_thing", "fnkey.taps", "fnkey.shift.taps", "fnkey.long_press.ms", "brand_new_header")) assertFalse(more.text.contains(n), n)
        assertEquals(base.dropped + 7, more.dropped)
        // the known counters are in, so the test is not passing because everything is out
        for (n in listOf("words.exact", "autocorrect.fired", "kpos.field.dec.top.taps")) assertTrue(base.text.contains("\"$n\""), n)
        assertTrue(base.text.contains("\"learned_corrections_automatic\":\"4\""))
    }

    @Test fun counterNamesAreAllowedOnlyByTheirFixedPatterns() {
        for (ok in listOf("words.exact", "prior.b12.touches", "sc.5.bs.letter", "sc.130.commit_wait.3", "cpu.m.158.t4.w1.calls", "kpos.field.dec.top.taps", "kpos.later.prt.rare.help",
            "modes.free_tail.taps", "modes.free_gauss.balanced5_tail.differs", "modes.free_tail.pair.free_gauss~free_tail.a_right.plain", "engine_taps.row2"))
            assertTrue(ShareAllowlist.counterAllowed(ok), ok)
        for (bad in listOf("words.exactly", "words.exact.x", "sigils.kept", "handles.kept", "addresses.kept", "words_skipped.email", "personal.fix", "app.dev.vibeboard.keyboard", "words.MARKERWORD",
            "prior.bx.touches", "fnkey.taps", "fnkey.shift.taps", "fnkey.a.b.c", "kpos.field.dec.top.taps.extra", "kpos.field.dec.legs.taps", "modes.free_tail.unknown", "", "words.exact\nwords.exact", "chars_typed ", "pick.slot.x"))
            assertFalse(ShareAllowlist.counterAllowed(bad), bad)
        assertTrue(ShareAllowlist.stageAllowed("suggest") && !ShareAllowlist.stageAllowed("MARKERSTAGE"))
    }

    @Test fun noDeviceNoPixelsNoGeometrySignatureNoTimeFinerThanAWeek() {
        val text = normal(plant = false)
        assertTrue(text.contains("\"device\"") && text.contains("\"width_px\":1080") && text.contains("\"signature\""))
        val r = ShareExport.build(text, env())
        val root = Json.parseToJsonElement(r.text).jsonObject
        assertEquals(setOf("kind", "share_schema", "source_schema", "install_id", "app_version", "build", "android_sdk", "screen_class", "exported_week", "dropped", "dropped_in", "header", "keys", "profiles", "touch", "timing", "settings"), root.keys)
        for (bad in listOf("device", "exported_day", "width_px", "height_px", "pitch_px", "row_height_px", "signature", "Phone")) assertFalse(r.text.contains(bad), bad)
        assertEquals("0.3.2-dev1", root["app_version"]!!.jsonPrimitive.content)
        assertEquals("phone", root["screen_class"]!!.jsonPrimitive.content)
        assertEquals(34, root["android_sdk"]!!.jsonPrimitive.content.toInt())
        assertEquals(week, root["exported_week"]!!.jsonPrimitive.content.toInt())
        assertEquals(id, root["install_id"]!!.jsonPrimitive.content)
        assertEquals(r.dropped, root["dropped"]!!.jsonPrimitive.content.toInt())
        // no tuning events, no sampled taps, no timed ring, no battery block
        for (bad in listOf("tuning", "sample", "sample_space", "ring", "battery", "swipe_log", "bksp_log", "calibration")) assertFalse(r.text.contains("\"$bad\":"), bad)
        // the geometry is in key pitches (the key 'a' is at 1 pitch from the left, 1.5 pitches from the top: 108/108, 210/108 (1.944))
        val p0 = root["profiles"]!!.jsonArray[0].jsonObject
        assertEquals("qwerty", p0["layout"]!!.jsonPrimitive.content)
        val a = p0["key_table"]!!.jsonArray.first { it.jsonArray[0].jsonPrimitive.content == "97" }.jsonArray
        assertEquals(1.0, a[1].jsonPrimitive.content.toDouble(), 1e-9); assertEquals(1.944, a[2].jsonPrimitive.content.toDouble(), 1e-9)
        // a key that is not a letter or digit is not named (an emoji key), one that is a letter of any script is
        val keys = root["keys"]!!.jsonObject
        assertTrue("97" in keys.keys && keys["97"]!!.jsonPrimitive.content == "a" && keys["1078"]?.jsonPrimitive?.content == "ж" && "128512" !in keys.keys)
    }

    @Test fun anotherLayoutNameReadsOther() {
        val r = ShareExport.build(normal(plant = true), env())
        assertEquals("other", Json.parseToJsonElement(r.text).jsonObject["profiles"]!!.jsonArray[0].jsonObject["layout"]!!.jsonPrimitive.content)
    }

    @Test fun landingStatisticsAreSummedOverWeeksAndSpeedsWithoutLoss() {
        val text = normal(plant = false)
        val src = Json.parseToJsonElement(text).jsonObject["touch"]!!.jsonObject["cells"]!!.jsonArray
        val share = Json.parseToJsonElement(ShareExport.build(text, env()).text).jsonObject["touch"]!!.jsonObject["cells"]!!.jsonObject
        val rows = share["rows"]!!.jsonArray
        fun sumN(a: JsonArray, col: Int) = a.sumOf { it.jsonArray[col].jsonPrimitive.content.toDouble() }
        assertEquals(sumN(src, 6), sumN(rows, 4), 1e-6)                         // n: column 6 of a source row, column 4 of a shared row
        assertEquals(sumN(src, 6 + 1), sumN(rows, 4 + 1), 1e-3)                 // sum_dx
        assertTrue(rows.size in 1 until src.size)
        assertEquals(listOf("profile", "tier", "target", "ctx") + CollectCodec.CELL_FIELDS, share["fields"]!!.jsonArray.map { it.jsonPrimitive.content })
        // no row has a week in it any more: the columns are profile, tier, target, ctx and the sums
        assertTrue(rows.all { it.jsonArray.size == 4 + CollectCodec.CELL_FIELDS.size })
    }

    @Test fun settingsKeepSwitchesNumbersAndChoicesButNeverTextOrTimeStamps() {
        val r = ShareExport.build(normal(), env())
        val entries = Json.parseToJsonElement(r.text).jsonObject["settings"]!!.jsonObject["entries"]!!.jsonArray.map { it.jsonObject }
        fun e(k: String) = entries.firstOrNull { it["key"]!!.jsonPrimitive.content == k }
        assertEquals("0", e("vb_auto_i")!!["value"]!!.jsonPrimitive.content)
        assertEquals("Rounded", e(Settings.PREF_THEME_STYLE)!!["value"]!!.jsonPrimitive.content)
        assertEquals("choice", e(Settings.PREF_THEME_STYLE)!!["type"]!!.jsonPrimitive.content)
        assertNull(e("vb_collect_warn_last"))                     // a time stamp
        assertNull(e("vb_start_suggestion_1")); assertNull(e("additional_subtypes")); assertNull(e("space_bar_text"))
        assertTrue(entries.size > 100)
        assertFalse(r.text.contains("omitted")); assertFalse(r.text.contains("unlisted"))
        // a choice outside its closed set is not shared even when the block lets it through
        val forged = """{"schema":48,"settings":{"version":1,"entries":[{"key":"theme_colors","type":"choice","value":"MARKERTHEME","default":"light","changed":1},{"key":"vb_auto_i","type":"bool","value":1,"default":1,"changed":0},
            {"key":"vb_big","type":"long","value":1700000000000,"default":0,"changed":1},{"key":"Bad Key","type":"bool","value":1,"default":1,"changed":0},{"key":"vb_text","type":"text","value":"x","default":null,"changed":null}],"omitted":[],"unlisted":0}}"""
        val f = ShareExport.build(forged, env())
        assertTrue(f.ok)
        assertEquals(1, Json.parseToJsonElement(f.text).jsonObject["settings"]!!.jsonObject["entries"]!!.jsonArray.size)
        assertFalse(f.text.contains("MARKERTHEME"))
    }

    @Test fun headerFieldsPassOnlyAsNumbersOrClosedWords() {
        val r = ShareExport.build(normal(plant = false), env())
        val h = Json.parseToJsonElement(r.text).jsonObject["header"]!!.jsonObject
        assertEquals("learned", h["key_gamma_source"]!!.jsonPrimitive.content)
        assertEquals("4", h["learned_corrections_automatic"]!!.jsonPrimitive.content)
        assertEquals("1.170", h["key_gamma_in_effect"]!!.jsonPrimitive.content)
        assertEquals("3.0,3.0,5.0,5.0,6.0,6.0,Infinity,Infinity", h["compare_modes_cap"]!!.jsonPrimitive.content)
        for (k in listOf("learned_corrections_pairs", "personal_store_entries", "device", "app_version", "android_sdk")) assertFalse(k in h.keys, k)
    }

    @Test fun verifyFindsEverythingOffTheList() {
        val good = ShareExport.build(normal(plant = false), env()).text
        assertEquals(0, ShareExport.verify(good, SettingsBlock.CHOICES))
        fun bad(t: String) = ShareExport.verify(t, SettingsBlock.CHOICES) > 0
        assertTrue(bad(good.replaceFirst("\"header\":{", "\"extra_text\":\"hello\",\"header\":{")))
        assertTrue(bad(good.replaceFirst("\"install_id\":\"$id\"", "\"install_id\":\"MARKERDEVICE\"")))
        assertTrue(bad(good.replaceFirst("\"words.exact\"", "\"words.exactly\"")))
        assertTrue(bad(good.replaceFirst("\"suggest\":{", "\"MARKERSTAGE\":{")))
        assertTrue(bad(good.replaceFirst("\"learned_corrections_automatic\":\"4\"", "\"learned_corrections_automatic\":\"four\"")))
        assertTrue(bad(good.replaceFirst("\"layout\":\"qwerty\"", "\"layout\":\"MARKERLAYOUT\"")))
        assertTrue(bad(good.replaceFirst("\"kind\":\"vibeboard-share\"", "\"kind\":\"vibeboard-collect\"")))
        assertTrue(bad(good.dropLast(5)))                               // a truncated document
        assertTrue(bad("[]"))
        assertTrue(bad(good.replaceFirst("\"keys\":{", "\"keys\":{\"98765\":\"abc\",")))
        assertTrue(bad(good.replaceFirst("\"dropped_in\":[", "\"dropped_in\":[\"MARKERDEVICE\",")))
    }

    @Test fun aMalformedOrForeignDocumentGivesNoText() {
        for (t in listOf("", "{", "[1,2]", "{\"schema\":48,\"touch\":{\"cells\":[[1,", "not json")) {
            val r = ShareExport.build(t, env())
            if (!r.ok) assertEquals("", r.text)
        }
        assertFalse(ShareExport.build("{\"schema\":48,\"touch\":{\"counters\":[", env()).ok)
        assertFalse(ShareExport.build(normal(plant = false), ShareExport.Env("NOT-AN-ID", week, 34, "phone", "0.3.2", 1, SettingsBlock.CHOICES)).ok)
    }

    @Test fun aTypicalFileIsSmall() {
        val text = normal(plant = false, taps = 20000)
        val r = ShareExport.build(text, env())
        System.getenv("VB_SHARE_SAMPLE")?.let { File(it).writeText(r.text) }   // a synthetic file for trying the analysis tools
        println("SHARE SIZE normal=${text.length} share=${r.text.length} dropped=${r.dropped} in=${r.groups} kept=${r.counts}")
        assertTrue(r.text.length < 600_000, "${r.text.length}")
        assertTrue(r.text.length < text.length / 2)
    }

    @Test fun theBuiltFileIsStableWhenBuiltTwice() {
        val text = normal(plant = false)
        assertEquals(ShareExport.build(text, env()).text, ShareExport.build(text, env()).text)
    }

    @Test fun theInstallIdentifierIsRandomPersistentAndResettable() {
        val app = RuntimeEnvironment.getApplication()
        ShareId.forget(app)
        val a = ShareId.get(app)
        assertTrue(Regex("[0-9a-f]{16}").matches(a))
        assertEquals(a, ShareId.get(app))
        val b = ShareId.reset(app)
        assertNotEquals(a, b); assertEquals(b, ShareId.get(app))
        // the identifier is not in the settings (so not in a settings backup)
        assertFalse(app.getSharedPreferences(app.packageName + "_preferences", 0).all.values.any { it.toString().contains(b) })
    }

    @Test fun theShareIntentCarriesOneFileOfTheExactTextAndNothingElse() {
        val app = RuntimeEnvironment.getApplication()
        val text = ShareExport.build(normal(plant = false), env()).text
        val f = ShareFiles.write(app, text, week)
        assertEquals(text, f.readText())
        val chooser = ShareFiles.intent(app, f, "Send with", "Statistics")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/json", send.type)
        val uri = send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme); assertEquals(app.packageName + ".share", uri.authority)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(setOf(Intent.EXTRA_STREAM, Intent.EXTRA_SUBJECT), send.extras!!.keySet())
        // an older share is removed when a new one is written; the folder holds only the file just written
        ShareFiles.write(app, text, week + 1)
        assertEquals(1, File(app.cacheDir, ShareFiles.DIR).listFiles()!!.size)
        ShareFiles.clean(app)
        assertEquals(0, File(app.cacheDir, ShareFiles.DIR).listFiles()!!.size)
    }

    @Test fun theAppStillHasNoInternetPermission() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.isFile }.readText()
        assertFalse(manifest.contains("android.permission.INTERNET"))
        assertTrue(manifest.contains("vb_share_paths") && manifest.contains("android:exported=\"false\""))
    }
}
