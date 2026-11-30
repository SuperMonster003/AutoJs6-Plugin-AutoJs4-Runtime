package io.github.supermonster003.autojs6.plugin.autojs4.runtime.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import android.os.Bundle
import android.os.LocaleList
import org.autojs.plugin.common.api.AutoJs6HostSettingsContract as Contract
import java.util.Locale
import java.util.concurrent.Executors

/** Appearance of the plugin's settings UI, isolated from the embedded AutoJs4 engine. */
internal data class HostAppearance(
    val languageTag: String,
    val dark: Boolean,
    val primary: Int,
    val primaryDark: Int,
    val accent: Int,
    /** The night mode policy of AutoJs6 is to follow the system. */
    val followsSystem: Boolean = false,
) {
    fun wrap(context: Context): Context = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply {
            val locale = Locale.forLanguageTag(languageTag)
            setLocales(LocaleList(locale))
            setLayoutDirection(locale)
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        },
    )

    companion object {
        private const val DEFAULT_COLOR = 0xffffdead.toInt()
        @Volatile var cached: HostAppearance? = null
        val worker = Executors.newSingleThreadExecutor()
        private var restored = false

        /**
         * The last host appearance. Before the first read of a process this is the copy the previous
         * process stored, so a page of a new process starts in the last AutoJs6 language, night mode
         * and theme. Main thread.
         */
        fun known(context: Context): HostAppearance? {
            if (!restored) {
                restored = true
                if (cached == null) cached = HostAppearanceCopy.load(context)
            }
            return cached
        }

        /** A read accepted by a page: kept for this process and stored for the next one. Main thread. */
        fun accept(context: Context, host: HostAppearance?) {
            val changed = known(context) != host
            cached = host
            if (changed) HostAppearanceCopy.store(context, host)
        }

        /** Call on a worker: acquiring the provider may start the host process. */
        fun read(context: Context): HostAppearance? = runCatching {
            context.contentResolver.acquireUnstableContentProviderClient(Uri.parse(Contract.CONTENT_URI))?.use {
                it.call(Contract.METHOD_GET_SETTINGS, null, null)?.let(::decode)
            }
        }.getOrNull()

        @Suppress("DEPRECATION")
        fun decode(value: Bundle): HostAppearance? = runCatching {
            require(!value.hasFileDescriptors())
            require(value.get(Contract.KEY_PROTOCOL_VERSION) == Contract.PROTOCOL_VERSION)
            require(value.get(Contract.KEY_HOST_PACKAGE_NAME) == Contract.HOST_PACKAGE_NAME)
            val tag = value.get(Contract.KEY_RESOLVED_LANGUAGE_TAG) as? String ?: return null
            require(tag.length in 2..80 && tag.matches(Regex("[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*")))
            require(Locale.Builder().setLanguageTag(tag).build().language.isNotBlank())
            HostAppearance(
                tag,
                value.get(Contract.KEY_DARK_MODE_ACTIVE) as? Boolean ?: return null,
                (value.get(Contract.KEY_THEME_COLOR_PRIMARY) as? Int ?: return null) or -0x1000000,
                (value.get(Contract.KEY_THEME_COLOR_PRIMARY_DARK) as? Int ?: return null) or -0x1000000,
                (value.get(Contract.KEY_THEME_COLOR_ACCENT) as? Int ?: return null) or -0x1000000,
                value.get(Contract.KEY_DARK_MODE_POLICY) == Contract.DARK_MODE_FOLLOW_SYSTEM,
            )
        }.getOrNull()

        /** The base context must still contain the system configuration, before wrap(). */
        fun resolve(systemContext: Context, host: HostAppearance? = known(systemContext)): HostAppearance {
            if (host != null) return host
            val configuration = systemContext.resources.configuration
            return HostAppearance(
                configuration.locales[0].toLanguageTag(),
                configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
                DEFAULT_COLOR,
                DEFAULT_COLOR,
                DEFAULT_COLOR,
            )
        }
    }
}

/**
 * The last host appearance stored for the next process: a cache, not a user choice, so neither a
 * settings export nor a backup lists it. Pure JVM apart from the preferences.
 */
internal object HostAppearanceCopy {
    const val FILE = "host-appearance"
    private const val KEY_LANGUAGE_TAG = "languageTag"
    private const val KEY_DARK = "dark"
    private const val KEY_PRIMARY = "primary"
    private const val KEY_PRIMARY_DARK = "primaryDark"
    private const val KEY_ACCENT = "accent"
    private const val KEY_FOLLOWS_SYSTEM = "followsSystem"

    fun entries(appearance: HostAppearance): Map<String, Any> = linkedMapOf(
        KEY_LANGUAGE_TAG to appearance.languageTag,
        KEY_DARK to appearance.dark,
        KEY_PRIMARY to appearance.primary,
        KEY_PRIMARY_DARK to appearance.primaryDark,
        KEY_ACCENT to appearance.accent,
        KEY_FOLLOWS_SYSTEM to appearance.followsSystem,
    )

    /** The stored copy, or null when a part is missing or malformed. */
    fun fromStored(values: Map<String, *>): HostAppearance? {
        return HostAppearance(
            languageTag = (values[KEY_LANGUAGE_TAG] as? String)
                ?.takeIf { Locale.forLanguageTag(it).language.isNotBlank() } ?: return null,
            dark = values[KEY_DARK] as? Boolean ?: return null,
            primary = values[KEY_PRIMARY] as? Int ?: return null,
            primaryDark = values[KEY_PRIMARY_DARK] as? Int ?: return null,
            accent = values[KEY_ACCENT] as? Int ?: return null,
            followsSystem = values[KEY_FOLLOWS_SYSTEM] as? Boolean ?: return null,
        )
    }

    /**
     * The copy for the first frame of a process. Of an AutoJs6 that follows the system only the
     * policy is kept: its night mode is the system's now, which may have changed since.
     */
    fun load(context: Context): HostAppearance? = runCatching { fromStored(preferences(context).all) }.getOrNull()
        ?.let { copy -> if (copy.followsSystem) copy.copy(dark = systemDark()) else copy }

    /** Stores [appearance]; null clears the copy, so a missing host falls back to the system. */
    fun store(context: Context, appearance: HostAppearance?) {
        val editor = preferences(context).edit().clear()
        appearance?.let(::entries)?.forEach { (key, value) ->
            when (value) {
                is Int -> editor.putInt(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> editor.putString(key, value.toString())
            }
        }
        editor.apply()
    }

    private fun preferences(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** The night mode of the system: this plugin never records one of its own. */
internal fun systemDark(): Boolean = Resources.getSystem().configuration.uiMode and
    Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
