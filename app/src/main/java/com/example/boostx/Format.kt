package com.example.boostx

import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Every number this app shows, formatted the same way.
 *
 * Two things have to hold, above all on the Arabic interface, which is full of untranslatable
 * technical text:
 *
 *  - **One numbering system.** Half the screen is "48 kHz", "dB", "Snapdragon 888" — strings
 *    that always carry Western digits. Letting the locale render *some* numbers in
 *    Arabic-Indic digits puts both systems in one line. Asking for the `-u-nu-latn` locale
 *    extension is not enough on its own: it does not survive every ROM's locale handling, so
 *    the formatting is pinned to [Locale.US] here where nothing can drop it.
 *
 *  - **Correct direction.** A left-to-right run dropped raw into a right-to-left paragraph
 *    gets reordered by the bidi algorithm — "48 kHz · 2ch" comes out as "kHz · 2ch 48".
 *    Isolate marks fix the order without changing a character.
 */
object Format {

    // Not cached: the app language can change while the process lives.
    private val bidi: BidiFormatter get() = BidiFormatter.getInstance()

    /** Isolates a left-to-right run so the surrounding Arabic cannot reorder it. */
    fun ltr(value: String): String =
        bidi.unicodeWrap(value, TextDirectionHeuristicsCompat.LTR)

    /** Isolates a run of unknown direction, detecting which way it actually reads. */
    fun auto(value: String): String = bidi.unicodeWrap(value)

    fun percent(value: Float): String = ltr(String.format(Locale.US, "%.1f%%", value))

    fun percent(value: Int): String = ltr(String.format(Locale.US, "%d%%", value))

    /**
     * The boost as a share of this output's headroom. The engine works on a 0–10 scale, and
     * printing that number with a percent sign put "10.0%" on screen at full boost.
     */
    fun boost(level: Float): String =
        percent((level / AudioController.MAX_BOOST_PERCENT * 100f).roundToInt())

    /** Signed, because a gain of zero and a cut of zero should not look the same. */
    fun db(value: Float): String = ltr(String.format(Locale.US, "%+.1f dB", value))

    fun ms(value: Float): String = ltr(String.format(Locale.US, "%.1f ms", value))
}
