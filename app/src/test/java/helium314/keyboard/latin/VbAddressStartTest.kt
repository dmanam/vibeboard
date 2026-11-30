// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.text.InputType
import androidx.core.content.edit
import dev.vibeboard.engine.personal.Boundary
import dev.vibeboard.personal.VbPersonal
import dev.vibeboard.predict.VbPredict
import helium314.keyboard.ShadowBinaryDictionaryUtils
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowInputMethodService
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A token that continues an address (the "com" of "example.com", "www.example.com/path", "name@mail.com") or follows a period with no space is no
 * sentence start: the personal store must not count it as the first word of a sentence, a line or a message (it would be suggested as "Com" at a start).
 * All text is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [
    ShadowLocaleManagerCompat::class,
    ShadowInputMethodManager2::class,
    ShadowInputMethodService::class,
    VbShadowKeyboardSwitcher::class,
    VbShadowHandler::class,
    VbShadowFacilitator::class,
    ShadowBinaryDictionaryUtils::class,
])
class VbAddressStartTest : VbInputHarness() {
    private val m get() = VbPersonal.model

    @BeforeTest fun on() {
        VbPersonal.resetForTest()
        VbPersonal.lockedForTest = false
        VbPersonal.inlineForTest = true
        VbPersonal.init(latinIME)
        VbPredict.init(latinIME)
        VbPredict.fieldClassForTest = { 0 }
        VbPredict.lockedForTest = false
        VbPredict.messages.clear(); VbPredict.messages.startField(null)
        latinIME.prefs().edit { putBoolean(Settings.PREF_AUTO_CORRECTION, false) }
        ShadowInputMethodService.currentImeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION
        setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
    }

    @AfterTest fun off() {
        VbPersonal.lockedForTest = null; VbPersonal.inlineForTest = false; VbPersonal.resetForTest()
        VbPredict.fieldClassForTest = null; VbPredict.lockedForTest = null
        VbPredict.messages.clear(); VbPredict.messages.startField(null)
    }

    private fun starts(word: String) = listOf(Boundary.SENTENCE, Boundary.LINE, Boundary.FIELD).sumOf { m.startCountOf(word, it) }

    @Test fun aDomainEndingIsNoSentenceStart() {
        for (urlDetection in listOf(false, true)) {
            latinIME.prefs().edit { putBoolean(Settings.PREF_URL_DETECTION, urlDetection) }
            for ((typed, tld) in listOf(
                "write to zorvan at example.com later " to "com",
                "see www.example.com/path now " to "com",
                "mail zorvan@example.com now " to "com",
                "open example.org and example.net too " to "org",
                "example.com " to "com",
                "end of it .com " to "com",
                "send foo.bar please " to "bar",
                "write to zorvan@example.co.uk soon " to "uk",
            )) {
                var seen = ""
                repeat(2) { type(typed); seen = ShadowInputMethodService.text.toString(); setText("") }
                assertEquals(0.0, starts(tld), 1e-9, "\"$tld\" counted as a start after typing \"$typed\" (urlDetection $urlDetection, field \"$seen\"): sentence ${m.startCountOf(tld, Boundary.SENTENCE)}")
            }
        }
    }

    @Test fun aRealSentenceStartIsStillCounted() {
        repeat(2) { type("see you. sure on monday is fine "); setText("") }
        assertEquals(2.0, m.startCountOf("sure", Boundary.SENTENCE, "you"), 1e-3)
    }
}
