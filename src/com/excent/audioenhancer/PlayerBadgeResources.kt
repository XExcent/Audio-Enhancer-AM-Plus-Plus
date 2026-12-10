package com.excent.audioenhancer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.View
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Apple Music host resource and navigation lookups with structural HostResolver support and ID caching.
 */
internal class PlayerBadgeResources(
    private val hostPackageName: String,
    private val hostClassLoader: ClassLoader,
    internal val resolver: HostResolver? = null,
) {
    private val navHelperLock = Any()
    private val idCache = ConcurrentHashMap<String, Int>()
    @Volatile private var navHelperResolved = false
    @Volatile private var navMethod: Method? = null

    private fun cachedIdentifier(context: Context, type: String, name: String): Int {
        val key = "$type:$name"
        idCache[key]?.let { return it }
        val resolved = runCatching { context.resources.getIdentifier(name, type, hostPackageName) }.getOrDefault(0)
        if (resolved != 0) idCache[key] = resolved
        return resolved
    }

    fun resolveId(context: Context, name: String): Int = cachedIdentifier(context, "id", name)

    fun resolveDrawableId(context: Context, name: String): Int = cachedIdentifier(context, "drawable", name)

    fun resolveStringId(context: Context, name: String): Int = cachedIdentifier(context, "string", name)

    fun resolveColorId(context: Context, name: String): Int = cachedIdentifier(context, "color", name)

    fun resolveDimenId(context: Context, name: String): Int = cachedIdentifier(context, "dimen", name)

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

    fun audioBadgeIconId(context: Context): Int = resolveId(context, ID_AUDIO_BADGE_ICON)
    fun settingsAudioQualityId(context: Context): Int = resolveId(context, ID_SETTINGS_AUDIO_QUALITY)

    fun nativeCornerRadiusDp(context: Context): Float {
        val id = resolveDimenId(context, DIMEN_CORNER_RADIUS_XL)
        if (id == 0) return 14f
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        return runCatching { context.resources.getDimension(id) / density }.getOrDefault(14f)
    }

    fun losslessNowPlayingIcon(context: Context): Drawable? = loadDrawable(context, DRAWABLE_NOWPLAYING_LOSSLESS)
    fun dolbyNowPlayingIcon(context: Context): Drawable? = loadDrawable(context, DRAWABLE_NOWPLAYING_DOLBY)

    /**
     * Reuses verified Apple Music 1626 dialog_quality_disclosure icons for Lossless / Hi-Res / Dolby;
     * High Quality, High Efficiency, and generic tiers render without an icon.
     */
    fun disclosureIcon(context: Context, tier: MenuQualityTier): Drawable? {
        if (!hasDisclosureIcon(tier)) return null
        return when (tier) {
            MenuQualityTier.LOSSLESS, MenuQualityTier.HI_RES ->
                loadDrawable(context, DRAWABLE_DISCLOSURE_LOSSLESS) ?: losslessNowPlayingIcon(context)
            MenuQualityTier.ATMOS ->
                loadDrawable(context, DRAWABLE_DISCLOSURE_DOLBY) ?: dolbyNowPlayingIcon(context)
            MenuQualityTier.HIGH, MenuQualityTier.EFFICIENT, MenuQualityTier.OTHER, MenuQualityTier.NONE -> null
        }
    }

    fun settingsButtonLabel(context: Context): String = loadString(context, STRING_SETTINGS, "设置")

    fun okButtonLabel(context: Context): String = loadString(context, STRING_OK, "好")

    fun badgeLabel(context: Context, tier: MenuQualityTier): String = when (tier) {
        MenuQualityTier.HI_RES -> loadString(context, STRING_HI_RES_INDICATOR, defaultBadgeLabel(tier))
        MenuQualityTier.LOSSLESS -> loadString(context, STRING_LOSSLESS_INDICATOR, defaultBadgeLabel(tier))
        MenuQualityTier.ATMOS -> loadString(context, STRING_AX_DOLBY_ATMOS, defaultBadgeLabel(tier))
        MenuQualityTier.HIGH -> loadString(context, STRING_HIGH_QUALITY_TITLE, defaultBadgeLabel(tier))
        MenuQualityTier.EFFICIENT -> loadString(context, STRING_HIGH_EFFICIENCY_TITLE, defaultBadgeLabel(tier))
        MenuQualityTier.OTHER, MenuQualityTier.NONE -> defaultBadgeLabel(tier)
    }

    fun tierTitle(context: Context, tier: MenuQualityTier, customTitle: String? = null): String {
        if (!customTitle.isNullOrBlank()) return customTitle
        return when (tier) {
            MenuQualityTier.HI_RES -> loadString(context, STRING_HI_RES_INDICATOR, defaultBadgeLabel(tier))
            MenuQualityTier.LOSSLESS -> loadString(context, STRING_LOSSLESS_INDICATOR, defaultBadgeLabel(tier))
            MenuQualityTier.ATMOS -> defaultBadgeLabel(tier)
            MenuQualityTier.HIGH -> loadString(context, STRING_HIGH_QUALITY_TITLE, defaultBadgeLabel(tier))
            MenuQualityTier.EFFICIENT -> loadString(context, STRING_HIGH_EFFICIENCY_TITLE, defaultBadgeLabel(tier))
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
            return "${format.bitDepth} 位/$khzText kHz ${format.codec}"
        }
        val khzText = if (khz > 0f) {
            (if (khz % 1f == 0f) khz.toInt().toString() else String.format(Locale.US, "%.1f", khz)) + " kHz"
        } else null
        when {
            format.bitDepth > 0 && khzText != null -> parts += "${format.bitDepth} 位/$khzText"
            format.bitDepth > 0 -> parts += "${format.bitDepth} 位"
            khzText != null -> parts += khzText
        }
        if (!format.codec.isNullOrBlank()) parts += format.codec
        if (format.bitrateBps > 0) parts += "${format.bitrateBps / 1000} kb/s"
        return parts.joinToString(" · ")
    }

    internal fun isNightMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * Resolves Apple Music native bottom bar / sheet surface color with theme attribute & night-mode fallbacks.
     */
    fun nativeBottomBarSurfaceColor(context: Context): Int? {
        for (name in arrayOf(COLOR_BACKGROUND_LAYER1, COLOR_APPLE_MATERIAL_BG)) {
            val id = resolveColorId(context, name)
            if (id != 0) {
                runCatching { return context.getColor(id) }
            }
        }
        val typed = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.colorBackground, typed, true)) {
            if (typed.resourceId != 0) {
                runCatching { return context.getColor(typed.resourceId) }
            }
            if (typed.type >= TypedValue.TYPE_FIRST_COLOR_INT && typed.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return typed.data
            }
        }
        return if (isNightMode(context)) 0xFF1C1C1E.toInt() else 0xFFF2F2F7.toInt()
    }

    fun nativeSurfaceStrokeColor(context: Context): Int {
        val fallback = if (isNightMode(context)) 0x33FFFFFF else 0x1A000000
        return loadColor(context, COLOR_APPLE_MATERIAL_STROKE, fallback)
    }

    fun nativeDividerColor(context: Context): Int {
        for (name in arrayOf(COLOR_TRANSLUCENT_SEPARATOR, COLOR_SEPARATOR)) {
            val id = resolveColorId(context, name)
            if (id != 0) {
                runCatching { return context.getColor(id) }
            }
        }
        return if (isNightMode(context)) 0xFF38383A.toInt() else 0xFFC6C6C8.toInt()
    }

    fun nativeLabelColor(context: Context): Int {
        val fallback = if (isNightMode(context)) Color.WHITE else Color.BLACK
        return loadColor(context, COLOR_LABEL, fallback)
    }

    fun nativeSecondaryLabelColor(context: Context): Int {
        val fallback = if (isNightMode(context)) 0x99EBEBF5.toInt() else 0x993C3C43.toInt()
        return loadColor(context, COLOR_SECONDARY_LABEL, fallback)
    }

    fun nativeHighlightColor(context: Context): Int {
        val fallback = if (isNightMode(context)) 0x14FFFFFF else 0x0D000000
        return loadColor(context, COLOR_TRACK_HIGHLIGHT, fallback)
    }

    fun nativeAccentColor(context: Context): Int {
        val typed = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.colorAccent, typed, true)) {
            val resolved = when {
                typed.resourceId != 0 -> runCatching { context.getColor(typed.resourceId) }.getOrNull()
                typed.type >= TypedValue.TYPE_FIRST_COLOR_INT && typed.type <= TypedValue.TYPE_LAST_COLOR_INT -> typed.data
                else -> null
            }
            if (resolved != null && isUsableAccentColor(resolved)) {
                return resolved
            }
        }
        return 0xFFFA233B.toInt()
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
        if (resolver != null) return resolver.resolveNavHelper()?.openMethod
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
        const val NAV_HELPER_CLASS = "M9.p"
        const val NAV_HELPER_METHOD = "a"

        @JvmStatic
        fun isUsableAccentColor(argb: Int): Boolean {
            val alpha = (argb ushr 24) and 0xFF
            if (alpha < 0x80) return false
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            val luminance = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
            // Reject near-black / achromatic dark theme defaults (e.g. #FF000000 on Apple Music player).
            if (luminance < 0.18f) return false
            if (maxC - minC < 24 && luminance < 0.75f) return false
            return true
        }

        const val ID_AUDIO_BADGE_ICON = "audio_badge_icon"
        const val ID_SETTINGS_AUDIO_QUALITY = "settings_audio_quality"

        const val DRAWABLE_NOWPLAYING_LOSSLESS = "ic_nowplaying_lossless"
        const val DRAWABLE_NOWPLAYING_DOLBY = "ic_nowplaying_dolby_atmos"
        const val DRAWABLE_DISCLOSURE_LOSSLESS = "ic_disclosure_lossless"
        const val DRAWABLE_DISCLOSURE_DOLBY = "ic_disclosure_dolby"

        const val STRING_LOSSLESS_INDICATOR = "player_lossless_indicator"
        const val STRING_HI_RES_INDICATOR = "player_hi_res_lossless_indicator"
        const val STRING_SETTINGS = "settings"
        const val STRING_OK = "OK"
        const val STRING_ENCODING_INT_PATTERN = "quality_disclosure_audio_encoding_integer_pattern"
        const val STRING_ENCODING_FLOAT_PATTERN = "quality_disclosure_audio_encoding_pattern"
        const val STRING_AX_DOLBY_ATMOS = "ax_dolby_atmos"
        const val STRING_HIGH_QUALITY_TITLE = "settings_streaming_option_high_quality_title"
        const val STRING_HIGH_EFFICIENCY_TITLE = "settings_streaming_option_high_efficiency_title"

        const val COLOR_BACKGROUND_LAYER1 = "background_color_layer1"
        const val COLOR_APPLE_MATERIAL_BG = "apple_material_background"
        const val COLOR_APPLE_MATERIAL_STROKE = "apple_material_stroke"
        const val COLOR_LABEL = "label_color"
        const val COLOR_SECONDARY_LABEL = "secondary_label_color"
        const val COLOR_SEPARATOR = "separator_color"
        const val COLOR_TRANSLUCENT_SEPARATOR = "translucent_separator_color"
        const val COLOR_TRACK_HIGHLIGHT = "track_highlight_color"

        const val DIMEN_CORNER_RADIUS_XL = "corner_radius_xl"

        fun defaultBadgeLabel(tier: MenuQualityTier): String = when (tier) {
            MenuQualityTier.HI_RES -> "高解析度无损"
            MenuQualityTier.LOSSLESS -> "无损"
            MenuQualityTier.ATMOS -> "Dolby Atmos"
            MenuQualityTier.HIGH -> "高质量"
            MenuQualityTier.EFFICIENT -> "高效"
            MenuQualityTier.OTHER -> "音质"
            MenuQualityTier.NONE -> ""
        }

        fun hasDisclosureIcon(tier: MenuQualityTier): Boolean =
            tier == MenuQualityTier.LOSSLESS ||
                tier == MenuQualityTier.HI_RES ||
                tier == MenuQualityTier.ATMOS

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
