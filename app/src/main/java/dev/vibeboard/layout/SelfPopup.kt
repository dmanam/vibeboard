// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard.layout

import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings

/**
 * "Add each key's own letter to its long-press menu" (Typing accuracy, off by default). With it on, the popup of every letter key of an alphabet keyboard also
 * holds the key's own character (a capital on the shifted keyboards, as the other popup entries are). Why: with key targets in a moving mode a key the language
 * model is sure of can cover a neighbor, and "Long-press symbols use" lets a long press reach the covered key's popup; this entry types the covered letter.
 *
 * Where the letter sits: the DEFAULT entry (what a release without sliding types) stays what it is today, entry 0 (the hint symbol or the first popup character).
 * The own letter is entry 1. In the popup layout of automatic order (all bundled layouts) entry 1 is the one directly beside the default entry on the side
 * toward the inside of the keyboard (right of it; left of it where the popup is flipped at the right edge of the keyboard), so on every key it is one step of
 * a slide away and the other entries keep their order, one place further out. A key without any popup gets a popup of just its own letter (entry 0). A popup in
 * fixed order (a layout author's explicit arrangement, none in the bundled layouts but one) is left alone. The letter is typed by the normal popup path: no
 * coordinates, so no tap statistics are made of it (it was not a tap at that place), and the word decoder sees the key's code as for any popup letter.
 */
object SelfPopup {
    const val PREF = "vb_self_popup"
    const val DEFAULT = false

    /** whether the switch is on (false while no settings are loaded) */
    @JvmStatic
    fun enabled(): Boolean = Settings.getValues()?.mVbSelfPopup ?: Defaults.PREF_VB_SELF_POPUP

    /** what the keyboard cache must be keyed by besides the layout: changes when the switch flips ([KeyboardLayoutSet]) */
    @JvmStatic
    fun cacheStamp(): Int = if (enabled()) 1 else 0

    /**
     * The spec of the own letter of a key made from [label] (its unshifted label, null for a key that has none) with spec code [code], or null when the key
     * is no letter key: a single letter code point, no explicit code other than that letter (KeyCode.NOT_SPECIFIED means the label is the code), no icon.
     */
    @JvmStatic
    fun ownSpec(label: String?, code: Int, hasIcon: Boolean, hasOutputText: Boolean): String? {
        if (label == null || hasIcon || hasOutputText || label.isEmpty()) return null
        val cp = label.codePointAt(0)
        if (Character.charCount(cp) != label.length || !Character.isLetter(cp)) return null
        if (code != KeyCode.NOT_SPECIFIED && code != cp) return null
        return label
    }

    /** [popups] (the popup specs of the key, null for none) with [own] as entry 1, or as the only entry; unchanged when it is there already or null */
    @JvmStatic
    fun insert(popups: Array<String>?, own: String): Array<String> {
        if (popups == null || popups.isEmpty()) return arrayOf(own)
        val at = popups.indexOf(own)
        if (at in 0..1) return popups   // the default entry itself, or already beside it
        // else (not there, or further out where a slide from the default does not reach it: the popup list of some layouts and language sources holds the letter late): entry 1
        val out = ArrayList<String>(popups.size + 1)
        out.add(popups[0]); out.add(own); for (i in 1 until popups.size) if (i != at) out.add(popups[i])
        return out.toTypedArray()
    }
}
