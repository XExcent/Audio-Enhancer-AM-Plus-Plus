package com.excent.audioenhancer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.View
import java.lang.reflect.Method
import java.util.Locale

/**
 * Verified Apple Music 7.0.3 (1626) resource and navigation lookups.
 * All resource names and class/method signatures are verified against apple-music-1626-base.apk.
 */
internal class PlayerBadgeResources(
    private val hostPackageName: String,
    private val hostClassLoader: ClassLoader,
) {
    private val navHelperLock = Any()
    @Volatile private var navHelperResolved = false
    @Volatile private var navMethod: Method? = null

    fun resolveId(context: Context, name: String): Int =
        runCatching { context.resources.getIdentifier(name, "id", hostPackageName) }.getOrDefault(0)

    fun resolveDrawableId(context: Context, name: String): Int =
        runCatching { context.resources.getIdentifier(name, "drawable", hostPackageName) }.getOrDefault(0)

    fun resolveStringId(context: Context, name: String): Int =
        runCatching { context.resources.getIdentifier(name, "string", hostPackageName) }.getOrDefault(0)

    fun resolveColorId(context: Context, name: String): Int =
        runCatching { context.resources.getIdentifier(name, "color", hostPackageName) }.getOrDefault(0)

    fun resolveDimenId(context: Context, name: String): Int =
        runCatching { context.resources.getIdentifier(name, "dimen", hostPackageName) }.getOrDefault(0)

    fun loadDrawable(context: Context, name: String): Drawable? {
        val id = resolveDrawableId(context, name)
        if (id == 0) return null
        return runCatching { context.getDrawable(id)?.mutate() }.getOrNull()
    }

    fun loadString(context: Context, name: String, fallback: String): String {
        val id = resolveStringId(context, name)
        if (id == 0) return fallback
        return runCatching { context.getString(id) }.getOrDefault(fallback).ifBlank { fallback }
    }

    fun loadColor(context: Context, name: String, fallback: Int): Int {
        val id = resolveColorId(context, name)
        if (id == 0) return fallback
        return runCatching { context.getColor(id) }.getOrDefault(fallback)
    }

    fun loadColorStateList(context: Context, name: String): ColorStateList? {
        val id = resolveColorId(context, name)
        if (id == 0) return null
        return runCatching { context.getColorStateList(id) }.getOrNull()
    }

    fun loadDimenPx(context: Context, name: String, fallbackPx: Int): Int {
        val id = resolveDimenId(context, name)
        if (id == 0) return fallbackPx
        return runCatching { context.resources.getDimensionPixelSize(id) }.getOrDefault(fallbackPx)
    }

    fun audioBadgeIconId(context: Context): Int = resolveId(context, ID_AUDIO_BADGE_ICON)
    fun settingsAudioQualityId(context: Context): Int = resolveId(context, ID_SETTINGS_AUDIO_QUALITY)

    fun losslessNowPlayingIcon(context: Context): Drawable? = loadDrawable(context, DRAWABLE_NOWPLAYING_LOSSLESS)
    fun dolbyNowPlayingIcon(context: Context): Drawable? = loadDrawable(context, DRAWABLE_NOWPLAYING_DOLBY)
    fun losslessBadgePillBackground(context: Context): Drawable? = loadDrawable(context, DRAWABLE_BG_LOSSLESS_BADGE)

    /**
     * Reuses verified Apple Music 1626 dialog_quality_disclosure icons where available.
     */
    fun disclosureIcon(context: Context, tier: MenuQualityTier): Drawable? = when (tier) {
        MenuQualityTier.LOSSLESS, MenuQualityTier.HI_RES ->
            loadDrawable(context, DRAWABLE_DISCLOSURE_LOSSLESS) ?: losslessNowPlayingIcon(context)
        MenuQualityTier.ATMOS ->
            loadDrawable(context, DRAWABLE_DISCLOSURE_DOLBY) ?: dolbyNowPlayingIcon(context)
        MenuQualityTier.HIGH, MenuQualityTier.EFFICIENT, MenuQualityTier.OTHER ->
            loadDrawable(context, DRAWABLE_NOWPLAYING_LOSSLESS)
        MenuQualityTier.NONE -> null
    }

    fun settingsButtonLabel(context: Context): String = loadString(context, STRING_SETTINGS, "设置")

    fun okButtonLabel(context: Context): String = loadString(context, STRING_OK, "好")

    fun badgeLabel(context: Context, tier: MenuQualityTier): String = when (tier) {
        MenuQualityTier.HI_RES -> loadString(context, STRING_HI_RES_INDICATOR, "高解析度无损")
        MenuQualityTier.LOSSLESS -> loadString(context, STRING_LOSSLESS_INDICATOR, "无损")
        MenuQualityTier.ATMOS -> loadString(context, STRING_AX_DOLBY_ATMOS, "Dolby Atmos")
        MenuQualityTier.HIGH -> "高品质"
        MenuQualityTier.EFFICIENT -> "标准"
        MenuQualityTier.OTHER -> "音质"
        MenuQualityTier.NONE -> ""
    }

    fun tierTitle(context: Context, tier: MenuQualityTier, customTitle: String? = null): String {
        if (!customTitle.isNullOrBlank()) return customTitle
        return when (tier) {
            MenuQualityTier.HI_RES -> loadString(context, STRING_HI_RES_INDICATOR, "高解析度无损")
            MenuQualityTier.LOSSLESS -> loadString(context, STRING_LOSSLESS_INDICATOR, "无损")
            MenuQualityTier.ATMOS -> "Dolby Atmos"
            MenuQualityTier.HIGH -> loadString(context, STRING_HIGH_QUALITY_TITLE, "高质量")
            MenuQualityTier.EFFICIENT -> loadString(context, STRING_HIGH_EFFICIENCY_TITLE, "标准")
            MenuQualityTier.OTHER -> "当前音频"
            MenuQualityTier.NONE -> "音频质量"
        }
    }

    /**
     * Formats encoding detail matching Apple Music 1626 q8.qb.a():
     * uses native quality_disclosure_audio_encoding_* pattern when bitDepth + sampleRate + codec are present.
     */
    fun formatEncodingSummary(context: Context, format: MenuRenderedFormat): String {
        if (!format.encodingSummary.isNullOrBlank()) return format.encodingSummary
        val parts = ArrayList<String>(4)
        val khz = if (format.sampleRateHz > 0) format.sampleRateHz / 1000f else 0f
        if (format.bitDepth > 0 && khz > 0f && !format.codec.isNullOrBlank()) {
            val patternName = if (khz % 1f == 0f) {
                STRING_ENCODING_INT_PATTERN
            } else {
                STRING_ENCODING_FLOAT_PATTERN
            }
            val patternId = resolveStringId(context, patternName)
            if (patternId != 0) {
                val formatted = runCatching {
                    String.format(context.getString(patternId), format.bitDepth, khz, format.codec)
                }.getOrNull()
                if (!formatted.isNullOrBlank()) return formatted
            }
            val khzText = if (khz % 1f == 0f) khz.toInt().toString() else String.format(Locale.US, "%.1f", khz)
            return "${format.bitDepth}-bit/$khzText kHz ${format.codec}"
        }
        if (format.bitDepth > 0) parts += "${format.bitDepth}-bit"
        if (khz > 0f) {
            val khzText = if (khz % 1f == 0f) khz.toInt().toString() else String.format(Locale.US, "%.1f", khz)
            parts += "$khzText kHz"
        }
        if (format.bitrateBps > 0) parts += "${format.bitrateBps / 1000} kb/s"
        if (!format.codec.isNullOrBlank()) parts += format.codec
        return parts.joinToString(" · ")
    }

    /**
     * Resolves Apple Music 1626 native bottom bar surface color (R.color.background_color_layer1).
     */
    fun nativeBottomBarSurfaceColor(context: Context): Int? {
        val id = resolveColorId(context, COLOR_BACKGROUND_LAYER1)
        if (id == 0) return null
        return runCatching { context.getColor(id) }.getOrNull()
    }

    fun nativeDividerColor(context: Context): Int {
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val fallback = if (isDark) Color.argb(46, 255, 255, 255) else Color.argb(28, 0, 0, 0)
        return loadColor(context, COLOR_DIVIDER_LIGHT_DARK, fallback)
    }

    /**
     * Invokes Apple Music 1626 native audio quality settings navigation:
     * M9.p.a(context, R.id.settings_audio_quality) — verified from com.apple.android.music.player.c1.
     */
    fun openNativeAudioQualitySettings(context: Context): Boolean {
        val destinationId = settingsAudioQualityId(context)
        if (destinationId == 0) return false
        val method = resolveNavMethod() ?: return false
        val targetContext = findActivity(context) ?: context
        return runCatching {
            method.invoke(null, targetContext, destinationId)
            true
        }.getOrDefault(false)
    }

    private fun resolveNavMethod(): Method? {
        if (navHelperResolved) return navMethod
        synchronized(navHelperLock) {
            if (navHelperResolved) return navMethod
            navMethod = runCatching {
                val navClass = Class.forName(NAV_HELPER_CLASS, false, hostClassLoader)
                navClass.getDeclaredMethod(NAV_HELPER_METHOD, Context::class.java, Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            }.getOrNull()
            navHelperResolved = true
            return navMethod
        }
    }

    companion object {
        const val HOST_PACKAGE = "com.apple.android.music"
        const val BINDING_CLASS = "q8.qb"
        const val BINDING_BASE_CLASS = "q8.pb"
        const val BINDING_EXECUTE_METHOD = "l"
        const val NAV_HELPER_CLASS = "M9.p"
        const val NAV_HELPER_METHOD = "a"

        const val ID_AUDIO_BADGE_ICON = "audio_badge_icon"
        const val ID_SETTINGS_AUDIO_QUALITY = "settings_audio_quality"

        const val DRAWABLE_NOWPLAYING_LOSSLESS = "ic_nowplaying_lossless"
        const val DRAWABLE_NOWPLAYING_DOLBY = "ic_nowplaying_dolby_atmos"
        const val DRAWABLE_DISCLOSURE_LOSSLESS = "ic_disclosure_lossless"
        const val DRAWABLE_DISCLOSURE_DOLBY = "ic_disclosure_dolby"
        const val DRAWABLE_BG_LOSSLESS_BADGE = "bg_lossless_audio_badge"

        const val STRING_LOSSLESS_INDICATOR = "player_lossless_indicator"
        const val STRING_HI_RES_INDICATOR = "player_hi_res_lossless_indicator"
        const val STRING_SETTINGS = "settings"
        const val STRING_OK = "OK"
        const val STRING_LOSSLESS_SOURCE_MESSAGE = "lossless_source_message"
        const val STRING_ENCODING_INT_PATTERN = "quality_disclosure_audio_encoding_integer_pattern"
        const val STRING_ENCODING_FLOAT_PATTERN = "quality_disclosure_audio_encoding_pattern"
        const val STRING_AX_DOLBY_ATMOS = "ax_dolby_atmos"
        const val STRING_HIGH_QUALITY_TITLE = "settings_streaming_option_high_quality_title"
        const val STRING_HIGH_EFFICIENCY_TITLE = "settings_streaming_option_high_efficiency_title"

        const val COLOR_BACKGROUND_LAYER1 = "background_color_layer1"
        const val COLOR_DIVIDER_LIGHT_DARK = "divider_color"
        const val COLOR_SELECTOR_AUDIO_BADGE = "selector_audio_badge"

        fun findActivity(context: Context?): Activity? {
            var current = context
            var hops = 0
            while (current != null && hops < 16) {
                if (current is Activity) return current
                val next = (current as? ContextWrapper)?.baseContext ?: return null
                if (next === current) return null
                current = next
                hops++
            }
            return null
        }

        fun viewWindowBounds(view: View): MenuBounds {
            val location = IntArray(2)
            view.getLocationInWindow(location)
            return MenuBounds(
                left = location[0].toFloat(),
                top = location[1].toFloat(),
                right = (location[0] + view.width).toFloat(),
                bottom = (location[1] + view.height).toFloat(),
            )
        }
    }
}
