package com.example.boostx

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * BoostX ships in Arabic only.
 *
 * Putting the Arabic strings in the default `values/` folder already guarantees Arabic text
 * on every system language, but text alone is not enough: layout direction follows the
 * *locale*, not the strings, so on an English phone the whole interface would render
 * left-to-right with Arabic in it. Pinning the application locale is what makes the frame
 * itself right-to-left — sliders, paddings, dialogs and all.
 */
class BoostXApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Only set it when it is not already ours. AppCompat persists this choice, and
        // re-setting it on every launch would ask for an activity recreate each time.
        val current = AppCompatDelegate.getApplicationLocales()
        if (current.isEmpty || current.toLanguageTags() != LOCALE_TAG) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(LOCALE_TAG))
        }
    }

    private companion object {
        /**
         * Arabic, but with Western digits.
         *
         * Plain `ar` numbers in Arabic-Indic digits, which reads badly here: half of this
         * screen is untranslatable technical text — "48 kHz", "dB", "Snapdragon 888" — that
         * always carries Western digits, so the default would mix the two numbering systems
         * inside a single line. The `-u-nu-latn` extension keeps one system throughout.
         */
        const val LOCALE_TAG = "ar-u-nu-latn"
    }
}
