// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.layout

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodSubtype
import androidx.core.content.edit
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowProximityInfo
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardElement
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.PopupKeysKeyboard
import helium314.keyboard.keyboard.internal.KeyboardBuilder
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.UniqueKeysCache
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.RichInputMethodSubtype
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Add each key's own letter to its long-press menu" under every combination of the inherited settings that change how a popup list is built: the order and the
 * sources of the popup keys, the hint labels, the number row and its hints, the redundant-popup filter, the extra popup keys, the Greek and number-key modes.
 * In every combination every letter key has its own letter in its menu, as entry 1 (entry 0 when it is the only one or already the default entry), and the entry
 * sits one step from the default entry in the popup keyboard, where a slide reaches it. The keyboard cache (a toggled switch must show at once) is checked too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowInputMethodManager2::class, ShadowProximityInfo::class])
class SelfPopupSettingsTest {
    private val latinIME = Robolectric.setupService(LatinIME::class.java)
    init { ShadowLog.setupLogging(); ShadowLog.stream = System.out }

    private fun subtype(): InputMethodSubtype {
        val xml = File("src/main/res/xml/method.xml").readText()
        val block = xml.substringAfter("android:imeSubtypeLocale=\"en_US\"").substringBefore("/>")
        val extra = Regex("android:imeSubtypeExtraValue=\"([^\"]*)\"").find(block)!!.groupValues[1]
        return InputMethodSubtype.InputMethodSubtypeBuilder().setSubtypeLocale("en_US").setLanguageTag("en-US").setSubtypeMode("keyboard").setSubtypeExtraValue(extra).build()
    }

    private fun layoutParams(): KeyboardLayoutSet.Params {
        val p = KeyboardLayoutSet.Params()
        fun set(name: String, value: Any) = KeyboardLayoutSet.Params::class.java.getDeclaredField(name).apply { isAccessible = true }.set(p, value)
        set("editorInfo", EditorInfo()); set("subtype", RichInputMethodSubtype.get(subtype())); set("keyboardWidth", 500); set("keyboardHeight", 300)
        set("settingsValues", Settings.getValues())
        return p
    }

    private fun build(element: KeyboardElement): Keyboard {
        val builder = KeyboardBuilder(latinIME, KeyboardParams(UniqueKeysCache.NO_CACHE))
        builder.load(KeyboardId(element, layoutParams()))
        return builder.build()
    }

    private fun letters(kb: Keyboard) = kb.sortedKeys.filter { it.label != null && it.label!!.length == 1 && Character.isLetter(it.label!![0]) && it.code > 0 }
    private fun Key.popups() = popupKeys?.map { it.mLabel }.orEmpty()

    // the settings, as the stored strings: "type,flag;type,flag" (Separators.KV and ENTRY)
    private fun order(vararg enabled: Pair<String, Boolean>) = enabled.joinToString(";") { "${it.first},${it.second}" }
    private val types = listOf("language_priority", "number", "symbols", "layout", "language")
    private val orders = buildList {
        add("default" to null)
        add("reversed" to order(*types.reversed().map { it to true }.toTypedArray()))
        add("none enabled" to order(*types.map { it to false }.toTypedArray()))
        for (t in types) add("only $t" to order(*types.map { it to (it == t) }.toTypedArray()))
        for (t in types) add("without $t" to order(*types.map { it to (it != t) }.toTypedArray()))
        add("number first" to order("number" to true, "language_priority" to true, "symbols" to true, "layout" to true, "language" to true))
    }
    private val hintOrders = listOf<String?>(null, order(*types.map { it to false }.toTypedArray()), order("layout" to true, "number" to true, "symbols" to true, "language_priority" to false, "language" to false),
        order("number" to true, "layout" to true, "symbols" to true, "language_priority" to false, "language" to false))

    private fun apply(order: String?, hints: String?, showHints: Boolean, popupHints: Boolean, numberRow: Boolean, numberHints: Boolean, redundant: Boolean, more: String,
                      tld: Boolean, greek: Boolean, numKeys: String, self: Boolean) = KeyboardLayoutSet.onSystemLocaleChanged().also { Unit }.let { latinIME.prefs().edit {
        fun s(k: String, v: String?) = if (v == null) remove(k) else putString(k, v)
        s(Settings.PREF_POPUP_KEYS_ORDER, order); s(Settings.PREF_POPUP_KEYS_HINT_ORDER, hints)
        putBoolean(Settings.PREF_SHOW_HINTS, showHints); putBoolean(Settings.PREF_SHOW_POPUP_HINTS, popupHints)
        putBoolean(Settings.PREF_SHOW_NUMBER_ROW, numberRow); putBoolean(Settings.PREF_SHOW_NUMBER_ROW_HINTS, numberHints)
        putBoolean(Settings.PREF_REMOVE_REDUNDANT_POPUPS, redundant); putString(Settings.PREF_MORE_POPUP_KEYS, more)
        putBoolean(Settings.PREF_SHOW_TLD_POPUP_KEYS, tld); putBoolean(Settings.PREF_VB_GREEK_POPUPS, greek); putString(Settings.PREF_VB_NUMBER_KEYS, numKeys)
        putBoolean(Settings.PREF_VB_SELF_POPUP, self)
    } }

    private fun check(label: String, elements: List<KeyboardElement>) {
        for (e in elements) {
            val kb = build(e)
            val keys = letters(kb)
            assertTrue(keys.size >= 26, "$label: letters in $e: ${keys.size}")
            val rightmost = keys.maxOf { it.x }
            for (k in keys) {
                val own = k.label!!
                val p = k.popups()
                val where = "$label, $e, key $own: menu $p"
                assertTrue(own in p, "own letter missing: $where")
                assertTrue(p.indexOf(own) <= 1, "own letter beyond entry 1: $where")
                assertTrue(p.size == 1 || p.indexOf(own) == 1 || p[0] == own, "own letter not beside the default: $where")
                assertTrue(!k.hasNoPanelAutoPopupKey(), "single-symbol auto type left on: $where")
                val popup = PopupKeysKeyboard.Builder(latinIME, k, kb, false, 0, 0, android.graphics.Paint()).build()
                val byLabel = popup.sortedKeys.associateBy { it.label }
                val ownKey = byLabel.getValue(own); val def = byLabel.getValue(p[0])
                val steps = Math.abs(ownKey.x - def.x) / def.width.toFloat()
                assertTrue(steps < 0.1f || steps in 0.9f..1.3f, "own letter more than one step from the default ($steps): $where")
                assertEquals(k.code, k.popupKeys!!.first { it.mLabel == own }.mCode, "code of the own entry: $where")
                if (k.x >= rightmost - 1 && p.size > 1 && p[0] != own) assertTrue(ownKey.x < def.x, "right edge: the own letter must be on the left: $where")
            }
        }
    }

    @AfterTest fun reset() { latinIME.prefs().edit { clear() }; KeyboardLayoutSet.onSystemLocaleChanged() }   // the locale cache keeps the popup sources of the last settings

    @Test fun everyCombinationOfThePopupSettings() {
        var n = 0
        val shifted = listOf(KeyboardElement.ALPHABET, KeyboardElement.ALPHABET_AUTOMATIC_SHIFTED)
        for ((name, o) in orders) for ((hi, h) in hintOrders.withIndex()) for (showHints in listOf(true, false)) for (numberRow in listOf(true, false)) {
            apply(o, h, showHints, popupHints = !showHints, numberRow = numberRow, numberHints = numberRow != showHints, redundant = false, more = "main", tld = true, greek = true, numKeys = "none", self = true)
            check("order $name, hint order #$hi, hints $showHints, number row $numberRow", shifted); n++
        }
        assertTrue(n >= 160, "combinations: $n")
    }

    @Test fun everyCombinationOfTheFiltersAndLanguageSources() {
        var n = 0
        for (redundant in listOf(false, true)) for (more in listOf("none", "main", "more", "all")) for (tld in listOf(true, false)) for (greek in listOf(true, false))
            for (numKeys in listOf("none", "latex", "shift", "super")) for (numberHints in listOf(true, false)) for ((name, o) in orders.filter { it.first in setOf("default", "reversed", "none enabled", "only number", "only symbols", "only language") }) {
                apply(o, null, true, false, true, numberHints, redundant, more, tld, greek, numKeys, true)
                check("order $name, redundant filter $redundant, more keys $more, tld $tld, greek $greek, number keys $numKeys, number hints $numberHints", listOf(KeyboardElement.ALPHABET)); n++
            }
        assertTrue(n >= 500, "combinations: $n")
    }

    /** the cached keyboard: a keyboard built with the switch off must not be handed out after the switch went on (the settings screen flips it while the keyboard process lives) */
    @Test fun aToggledSwitchShowsAtOnceThroughTheKeyboardCache() {
        apply(null, null, true, false, true, false, false, "main", true, true, "none", false)
        fun cached(): Keyboard = KeyboardLayoutSet.Builder(latinIME, EditorInfo(), Settings.getValues()).setKeyboardGeometry(500, 300).setSubtype(RichInputMethodSubtype.get(subtype())).build().getKeyboard(KeyboardElement.ALPHABET)
        assertTrue(letters(cached()).all { it.label!! !in it.popups() }, "off: no own letter")
        latinIME.prefs().edit { putBoolean(Settings.PREF_VB_SELF_POPUP, true) }
        assertTrue(letters(cached()).all { it.label!! in it.popups() }, "on: own letters")
        assertTrue(SelfPopup.cacheStamp() != 0 && SelfPopup.enabled())
        latinIME.prefs().edit { putBoolean(Settings.PREF_VB_SELF_POPUP, false) }
        assertTrue(SelfPopup.cacheStamp() == 0)
    }
}
