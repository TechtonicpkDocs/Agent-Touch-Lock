package pk.techtonic.touchlock

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.Locale

/**
 * v1.3.0 language system. Professional English is the default on a fresh
 * install; the user can switch to professional Urdu (script) from the top
 * toggle. The choice is stored in the same SharedPreferences file as the
 * other settings, so it survives restarts and updates.
 *
 * Activities and the foreground service wrap their base context with
 * [wrap] in attachBaseContext, so res/values (English) or res/values-ur
 * (Urdu) resources are selected and the layout direction follows the
 * language (LTR for English, RTL for Urdu). Code that builds messages
 * outside an activity (controller, service, receiver) calls [localized]
 * to get a context in the currently selected language, so notifications,
 * dialogs, toasts and error messages always match the UI language.
 */
object LocaleHelper {

    const val PREFS_NAME = "touchlock"
    const val KEY_LANGUAGE = "app_language"
    const val LANG_EN = "en"
    const val LANG_UR = "ur"

    /** Currently selected language code ("en" default, or "ur"). */
    fun language(context: Context): String {
        val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, LANG_EN)
        return if (stored == LANG_UR) LANG_UR else LANG_EN
    }

    fun isUrdu(context: Context): Boolean = language(context) == LANG_UR

    /** Wrap [context] in the currently selected language. */
    fun wrap(context: Context): Context = localizedFor(context, language(context))

    /** A context whose resources use the currently selected language. */
    fun localized(context: Context): Context = wrap(context)

    /** A context whose resources use [lang], with matching layout direction. */
    fun localizedFor(context: Context, lang: String): Context {
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    /**
     * Format a number for display: Western digits in English mode, Urdu
     * digits (۰۱۲۳۴۵۶۷۸۹) in Urdu mode. Non-digit characters pass through.
     */
    fun num(context: Context, value: Any): String {
        val text = value.toString()
        if (!isUrdu(context)) return text
        val out = StringBuilder(text.length)
        for (c in text) {
            out.append(if (c in '0'..'9') ('\u06F0' + (c - '0')) else c)
        }
        return out.toString()
    }

    @Volatile
    private var nastaleeq: Typeface? = null

    /**
     * The embedded Jameel Noori Nastaleeq subset (assets/fonts). Loaded
     * once and cached; returns null only if the asset cannot be read, in
     * which case Urdu text falls back to the system font instead of
     * crashing.
     */
    fun nastaleeqTypeface(context: Context): Typeface? {
        nastaleeq?.let { return it }
        synchronized(this) {
            nastaleeq?.let { return it }
            return try {
                val tf = Typeface.createFromAsset(
                    context.applicationContext.assets,
                    "fonts/jameel_noori_nastaleeq.ttf"
                )
                nastaleeq = tf
                tf
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Apply Nastaleeq to every TextView under [root] (buttons, switches,
     * radio buttons and the manual-minutes field included): typeface with
     * the view's existing style preserved, 1.3 line spacing, font padding
     * kept so tall Nastaleeq glyphs are not clipped, and text scaled up
     * 20% for Nastaleeq legibility. The English language chip is skipped
     * so it always renders in the default font. Called once per activity
     * creation (the activity is recreated on a language switch, so sizes
     * never compound).
     */
    fun applyNastaleeq(context: Context, root: View) {
        val tf = nastaleeqTypeface(context) ?: return
        applyRecursive(root, tf)
    }

    private fun applyRecursive(view: View, tf: Typeface) {
        if (view.id == R.id.lang_english_button) return
        if (view is TextView) {
            val style = view.typeface?.style ?: Typeface.NORMAL
            view.setTypeface(tf, style)
            view.includeFontPadding = true
            view.setLineSpacing(0f, 1.3f)
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, view.textSize * 1.2f)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyRecursive(view.getChildAt(i), tf)
            }
        }
    }

    /** Nastaleeq for a single TextView (the Urdu language chip in English mode). */
    fun applyNastaleeqTo(context: Context, textView: TextView) {
        val tf = nastaleeqTypeface(context) ?: return
        val style = textView.typeface?.style ?: Typeface.NORMAL
        textView.setTypeface(tf, style)
        textView.includeFontPadding = true
        textView.setLineSpacing(0f, 1.3f)
    }
}
