package dev.axiomcap

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.util.Locale

internal enum class AppLanguage(val tag: String) {
    SYSTEM(""), CHINESE("zh"), ENGLISH("en");

    val label get() = when (this) {
        SYSTEM -> uiText(R.string.follow_system)
        CHINESE -> "简体中文"
        ENGLISH -> "English"
    }

    companion object {
        fun from(tag: String?) = entries.firstOrNull { it.tag == tag } ?: SYSTEM
    }
}

// Keep the device preference separate from the workspace shared with paired clients.
private const val LANGUAGE = "language"
private val Context.languagePreferences get() = getSharedPreferences("device", Context.MODE_PRIVATE)

internal val Context.appLanguage: AppLanguage
    get() = if (Build.VERSION.SDK_INT >= 33) {
        val locales = getSystemService(LocaleManager::class.java).applicationLocales
        if (locales.isEmpty) AppLanguage.SYSTEM else AppLanguage.from(locales[0]?.language)
    } else {
        AppLanguage.from(languagePreferences.getString(LANGUAGE, null))
    }

internal fun Context.withAppLanguage(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    val language = appLanguage
    if (language == AppLanguage.SYSTEM) return this
    return createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(language.tag)) })
}

internal tailrec fun Context.requireActivity(): Activity = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.requireActivity()
    else -> error("Expected an activity context")
}

internal fun Activity.setAppLanguage(language: AppLanguage) {
    if (appLanguage == language) return
    if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(language.tag)
    } else {
        languagePreferences.edit { putString(LANGUAGE, language.tag) }
        updateLanguageResources(application)
        recreate()
    }
}

// Models, notifications and overlays also produce UI text outside composition.
// Hold only application resources. Resolve labels when used, including enum titles.
// A language change must also invalidate long-lived derivedStateOf labels.
internal var stringLookup by mutableStateOf<(Int) -> String>({ error("Language resources not initialized") })

internal fun updateLanguageResources(context: Context) {
    if (Build.VERSION.SDK_INT >= 33 && context.languagePreferences.contains(LANGUAGE)) {
        val manager = context.getSystemService(LocaleManager::class.java)
        val old = AppLanguage.from(context.languagePreferences.getString(LANGUAGE, null))
        if (manager.applicationLocales.isEmpty && old != AppLanguage.SYSTEM) {
            manager.applicationLocales = LocaleList.forLanguageTags(old.tag)
        }
        context.languagePreferences.edit { remove(LANGUAGE) }
    }
    val localized = context.withAppLanguage()
    // Android treats Hans and Hant as different scripts. Offer our Simplified
    // Chinese translation for all Chinese regional settings.
    val resources = if (localized.resources.configuration.locales[0]?.language == "zh") {
        localized.createConfigurationContext(Configuration().apply { setLocale(Locale.SIMPLIFIED_CHINESE) }).resources
    } else localized.resources
    stringLookup = resources::getString
}

internal fun uiText(@StringRes id: Int) = stringLookup(id)
internal fun uiText(@StringRes id: Int, vararg args: Any?) = stringLookup(id).format(Locale.ROOT, *args)
