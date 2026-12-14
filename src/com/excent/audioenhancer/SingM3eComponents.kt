/*
 * Zero-dependency Material 3 Expressive (M3E) design system & components for AM++ Sing.
 * Visual architecture and motion language inspired by Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0), implemented purely with
 * Compose Foundation, Animation, Graphics, and Android 12+ Material You system colors.
 */
package com.excent.audioenhancer

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@Immutable
internal data class SingM3eColors(
    val isDark: Boolean,
    val isDynamic: Boolean,
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val background: Color,
    val surfaceContainer: Color,
    val surfaceContainerHigh: Color,
    val surfaceContainerHighest: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val outlineVariant: Color,
    val warning: Color,
    val onWarning: Color,
    val error: Color,
    val errorContainer: Color,
    val onErrorContainer: Color,
)

internal val LocalSingM3eColors = compositionLocalOf { singClassicDarkColors() }

internal fun singClassicDarkColors(): SingM3eColors = SingM3eColors(
    isDark = true,
    isDynamic = false,
    primary = Color(0xFF0091FF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF004A80),
    onPrimaryContainer = Color(0xFFD1E8FF),
    secondaryContainer = Color(0xFF23262E),
    onSecondaryContainer = Color(0xFFE4E7F0),
    background = Color(0xFF0B0C0F),
    surfaceContainer = Color(0xFF16171C),
    surfaceContainerHigh = Color(0xFF22242C),
    surfaceContainerHighest = Color(0xFF2F323D),
    onSurface = Color(0xFFF5F6FA),
    onSurfaceVariant = Color(0xFF9EA2B0),
    outline = Color(0xFF6E7280),
    outlineVariant = Color(0xFF2C2F3A),
    warning = Color(0xFFFFB74D),
    onWarning = Color(0xFF3E2723),
    error = Color(0xFFFF6B6B),
    errorContainer = Color(0xFF3B191C),
    onErrorContainer = Color(0xFFFFDAD6),
)

internal fun singClassicLightColors(): SingM3eColors = SingM3eColors(
    isDark = false,
    isDynamic = false,
    primary = Color(0xFF0077E6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD4E9FF),
    onPrimaryContainer = Color(0xFF001D36),
    secondaryContainer = Color(0xFFE5EAF2),
    onSecondaryContainer = Color(0xFF1B2430),
    background = Color(0xFFF2F3F7),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEBEEF5),
    surfaceContainerHighest = Color(0xFFDCE1EC),
    onSurface = Color(0xFF17191F),
    onSurfaceVariant = Color(0xFF5F6472),
    outline = Color(0xFF797E8C),
    outlineVariant = Color(0xFFD3D7E2),
    warning = Color(0xFFD97706),
    onWarning = Color(0xFFFFFFFF),
    error = Color(0xFFD32F2F),
    errorContainer = Color(0xFFFFEBEE),
    onErrorContainer = Color(0xFF7F1D1D),
)

private fun readSystemColor(context: Context, resId: Int): Color? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    return runCatching { Color(context.getColor(resId)) }.getOrNull()
}

internal fun resolveSingM3eColors(context: Context, dark: Boolean): SingM3eColors {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val a1_100 = readSystemColor(context, android.R.color.system_accent1_100)
        val a1_200 = readSystemColor(context, android.R.color.system_accent1_200)
        val a1_600 = readSystemColor(context, android.R.color.system_accent1_600)
        val a1_700 = readSystemColor(context, android.R.color.system_accent1_700)
        val a1_800 = readSystemColor(context, android.R.color.system_accent1_800)
        val a1_900 = readSystemColor(context, android.R.color.system_accent1_900)
        val a2_100 = readSystemColor(context, android.R.color.system_accent2_100)
        val a2_700 = readSystemColor(context, android.R.color.system_accent2_700)
        val a2_900 = readSystemColor(context, android.R.color.system_accent2_900)
        val n1_10 = readSystemColor(context, android.R.color.system_neutral1_10)
        val n1_50 = readSystemColor(context, android.R.color.system_neutral1_50)
        val n1_100 = readSystemColor(context, android.R.color.system_neutral1_100)
        val n1_200 = readSystemColor(context, android.R.color.system_neutral1_200)
        val n1_700 = readSystemColor(context, android.R.color.system_neutral1_700)
        val n1_800 = readSystemColor(context, android.R.color.system_neutral1_800)
        val n1_900 = readSystemColor(context, android.R.color.system_neutral1_900)
        val n2_200 = readSystemColor(context, android.R.color.system_neutral2_200)
        val n2_400 = readSystemColor(context, android.R.color.system_neutral2_400)
        val n2_600 = readSystemColor(context, android.R.color.system_neutral2_600)
        val n2_700 = readSystemColor(context, android.R.color.system_neutral2_700)

        if (a1_200 != null && a1_600 != null && n1_900 != null && n1_50 != null && n1_100 != null) {
            return if (dark) {
                SingM3eColors(
                    isDark = true,
                    isDynamic = true,
                    primary = a1_200,
                    onPrimary = a1_800 ?: Color(0xFF002F5C),
                    primaryContainer = a1_700 ?: Color(0xFF004880),
                    onPrimaryContainer = a1_100 ?: Color(0xFFD6E6FF),
                    secondaryContainer = a2_700 ?: Color(0xFF2D3340),
                    onSecondaryContainer = a2_100 ?: Color(0xFFE3E7F2),
                    background = Color(0xFF0F1014).blendWith(n1_900, 0.35f),
                    surfaceContainer = Color(0xFF1A1C22).blendWith(n1_900, 0.45f),
                    surfaceContainerHigh = Color(0xFF242730).blendWith(n1_800 ?: n1_900, 0.40f),
                    surfaceContainerHighest = Color(0xFF303340).blendWith(n1_700 ?: n1_800 ?: n1_900, 0.35f),
                    onSurface = n1_100,
                    onSurfaceVariant = n2_200 ?: Color(0xFFBFC4D0),
                    outline = n2_400 ?: Color(0xFF8C909E),
                    outlineVariant = n2_700 ?: Color(0xFF3F434E),
                    warning = Color(0xFFFFB74D),
                    onWarning = Color(0xFF3E2723),
                    error = Color(0xFFFFB4AB),
                    errorContainer = Color(0xFF541C1E),
                    onErrorContainer = Color(0xFFFFDAD6),
                )
            } else {
                SingM3eColors(
                    isDark = false,
                    isDynamic = true,
                    primary = a1_600,
                    onPrimary = Color.White,
                    primaryContainer = a1_100 ?: Color(0xFFD5E6FF),
                    onPrimaryContainer = a1_900 ?: Color(0xFF001C3A),
                    secondaryContainer = a2_100 ?: Color(0xFFE3E8F2),
                    onSecondaryContainer = a2_900 ?: Color(0xFF1A202C),
                    background = n1_50,
                    surfaceContainer = Color.White.blendWith(n1_10 ?: Color.White, 0.25f),
                    surfaceContainerHigh = n1_100,
                    surfaceContainerHighest = n1_200 ?: Color(0xFFDDE1EC),
                    onSurface = n1_900,
                    onSurfaceVariant = n2_600 ?: Color(0xFF565B68),
                    outline = n2_400 ?: Color(0xFF7B808E),
                    outlineVariant = n2_200 ?: Color(0xFFD2D6E2),
                    warning = Color(0xFFD97706),
                    onWarning = Color.White,
                    error = Color(0xFFBA1A1A),
                    errorContainer = Color(0xFFFFDAD6),
                    onErrorContainer = Color(0xFF410002),
                )
            }
        }
    }
    return if (dark) singClassicDarkColors() else singClassicLightColors()
}

private fun Color.blendWith(other: Color, ratio: Float): Color {
    val r = ratio.coerceIn(0f, 1f)
    val inv = 1f - r
    return Color(
        red = red * inv + other.red * r,
        green = green * inv + other.green * r,
        blue = blue * inv + other.blue * r,
        alpha = alpha * inv + other.alpha * r,
    )
}

@Composable
internal fun SingM3eTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val colors = remember(context, dark) { resolveSingM3eColors(context, dark) }
    CompositionLocalProvider(LocalSingM3eColors provides colors) {
        content()
    }
}

// Expressive motion springs (Material 3 Expressive spatial & effects tokens)
internal fun <T> singSpatialSpring() = spring<T>(
    dampingRatio = 0.72f,
    stiffness = 420f,
)

internal fun <T> singEffectSpring() = spring<T>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 500f,
)

@Composable
internal fun SingText(
    text: String,
    color: Color = LocalSingM3eColors.current.onSurface,
    fontSize: TextUnit = 14.sp,
    fontWeight: FontWeight = FontWeight.Normal,
    lineHeight: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
        style = TextStyle(
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            lineHeight = lineHeight,
            textAlign = textAlign,
        ),
    )
}

@Composable
internal fun SingSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    SingText(
        text = title,
        color = if (colors.isDynamic) colors.primary else colors.onSurfaceVariant,
        fontSize = 13.5.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 12.dp, top = 20.dp, bottom = 8.dp),
    )
}

internal fun singGroupedItemShape(index: Int, total: Int): RoundedCornerShape = when {
    total <= 1 -> RoundedCornerShape(18.dp)
    index == 0 -> RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    index == total - 1 -> RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 18.dp, bottomEnd = 18.dp)
    else -> RoundedCornerShape(4.dp)
}

internal class SingGroupedSectionScope {
    val items = mutableListOf<Pair<Any?, @Composable () -> Unit>>()
    fun item(key: Any? = null, content: @Composable () -> Unit) {
        items.add(key to content)
    }
}

@Composable
internal fun SingGroupedSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    sectionKey: Any? = null,
    content: SingGroupedSectionScope.() -> Unit,
) {
    val colors = LocalSingM3eColors.current
    key(sectionKey) {
        val scope = SingGroupedSectionScope().apply(content)
        val entries = scope.items
        Column(modifier = modifier.fillMaxWidth()) {
            if (!title.isNullOrBlank()) {
                SingSectionHeader(title = title)
            }
            entries.forEachIndexed { index, (itemKey, itemContent) ->
                key(itemKey ?: index) {
                    if (index > 0) {
                        Spacer(Modifier.height(2.dp))
                    }
                    val shape = singGroupedItemShape(index, entries.size)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(colors.surfaceContainer),
                    ) {
                        itemContent()
                    }
                }
            }
        }
    }
}

@Composable
internal fun SingM3eDivider(
    modifier: Modifier = Modifier,
    alpha: Float = 0.55f,
) {
    val colors = LocalSingM3eColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(colors.outlineVariant.copy(alpha = alpha)),
    )
}

@Composable
internal fun SingStatusBadge(
    text: String,
    highlighted: Boolean = false,
    warning: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val bg = when {
        warning -> colors.warning.copy(alpha = if (colors.isDark) 0.22f else 0.16f)
        !highlighted -> colors.surfaceContainerHigh
        colors.isDynamic -> colors.primary
        else -> colors.primary.copy(alpha = 0.18f)
    }
    val fg = when {
        warning -> colors.warning
        !highlighted -> colors.onSurfaceVariant
        colors.isDynamic -> colors.onPrimary
        else -> colors.primary
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        SingText(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (highlighted || warning) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Material 3 Expressive Switch with spring-animated thumb growth and checkmark glyph.
 */
@Composable
internal fun SingM3eSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val thumbFraction by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = singSpatialSpring(),
        label = "switchPos",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.primary else colors.surfaceContainerHighest,
        animationSpec = singEffectSpring(),
        label = "switchTrack",
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) Color.Transparent else colors.outline.copy(alpha = 0.72f),
        animationSpec = singEffectSpring(),
        label = "switchBorder",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) colors.onPrimary else colors.outline,
        animationSpec = singEffectSpring(),
        label = "switchThumb",
    )
    val checkAlpha by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = singEffectSpring(),
        label = "switchCheck",
    )

    Box(
        modifier = modifier
            .size(width = 52.dp, height = 32.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Switch,
                onClick = { onCheckedChange(!checked) },
            ),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val r = h / 2f
            drawRoundRect(
                color = trackColor,
                cornerRadius = CornerRadius(r, r),
            )
            if (borderColor.alpha > 0.01f) {
                val strokeW = 2.dp.toPx()
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(strokeW / 2f, strokeW / 2f),
                    size = Size(w - strokeW, h - strokeW),
                    cornerRadius = CornerRadius(r - strokeW / 2f, r - strokeW / 2f),
                    style = Stroke(width = strokeW),
                )
            }
            val minRadius = 8.dp.toPx()
            val maxRadius = 12.dp.toPx()
            val thumbRadius = minRadius + (maxRadius - minRadius) * thumbFraction
            val startCx = h / 2f
            val endCx = w - h / 2f
            val cx = startCx + (endCx - startCx) * thumbFraction
            val cy = h / 2f
            drawCircle(color = thumbColor, radius = thumbRadius, center = Offset(cx, cy))

            if (checkAlpha > 0.05f) {
                val s = thumbRadius * 0.52f
                val path = Path().apply {
                    moveTo(cx - s * 0.85f, cy + s * 0.05f)
                    lineTo(cx - s * 0.2f, cy + s * 0.7f)
                    lineTo(cx + s * 0.9f, cy - s * 0.55f)
                }
                drawPath(
                    path = path,
                    color = colors.primary.copy(alpha = checkAlpha),
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

/**
 * Material 3 Expressive RadioButton with bouncy inner dot.
 */
@Composable
internal fun SingM3eRadioButton(
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val dotScale by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = singSpatialSpring(),
        label = "radioDot",
    )
    val ringColor by animateColorAsState(
        targetValue = if (selected) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.65f),
        animationSpec = singEffectSpring(),
        label = "radioRing",
    )
    Box(
        modifier = modifier
            .size(24.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) {
            val stroke = 2.dp.toPx()
            drawCircle(
                color = ringColor,
                radius = (size.minDimension - stroke) / 2f,
                style = Stroke(width = stroke),
            )
            if (dotScale > 0.02f) {
                drawCircle(
                    color = colors.primary,
                    radius = (size.minDimension * 0.26f) * dotScale,
                )
            }
        }
    }
}

/**
 * Material 3 Expressive Connected Button Group:
 * Outer ends have full pill corners (20dp), inner joints have tight corners (5dp),
 * and the active segment morphs smoothly to a full pill with spring physics.
 */
@Composable
internal fun <T> SingM3eConnectedButtonGroup(
    items: List<T>,
    selectedIndex: Int,
    labelOf: (T) -> String,
    enabled: Boolean = true,
    onSelect: (Int, T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        items.forEachIndexed { index, item ->
            val selected = index == selectedIndex
            val outerCorner = 20.dp
            val innerCorner = 5.dp
            val startCorner by animateDpAsState(
                targetValue = if (selected || index == 0) outerCorner else innerCorner,
                animationSpec = singSpatialSpring(),
                label = "btnStartCorner",
            )
            val endCorner by animateDpAsState(
                targetValue = if (selected || index == items.lastIndex) outerCorner else innerCorner,
                animationSpec = singSpatialSpring(),
                label = "btnEndCorner",
            )
            val bg by animateColorAsState(
                targetValue = if (selected) colors.primary else colors.surfaceContainerHigh,
                animationSpec = singEffectSpring(),
                label = "btnBg",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                animationSpec = singEffectSpring(),
                label = "btnFg",
            )
            val shape = RoundedCornerShape(
                topStart = startCorner,
                bottomStart = startCorner,
                topEnd = endCorner,
                bottomEnd = endCorner,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .alpha(if (enabled) 1f else 0.42f)
                    .clip(shape)
                    .background(bg)
                    .clickable(enabled = enabled, role = Role.Button) { onSelect(index, item) }
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                SingText(
                    text = labelOf(item),
                    color = fg,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Material 3 Expressive Pill Action Button with spring press scale.
 */
@Composable
internal fun SingM3eActionButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    height: Dp = 44.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp),
    modifier: Modifier = Modifier,
    content: @Composable RowScope.(contentColor: Color) -> Unit,
) {
    val colors = LocalSingM3eColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = singSpatialSpring(),
        label = "actionScale",
    )
    val corner by animateDpAsState(
        targetValue = if (pressed && enabled) 12.dp else 22.dp,
        animationSpec = singSpatialSpring(),
        label = "actionCorner",
    )
    val bg by animateColorAsState(
        targetValue = when {
            !enabled -> colors.surfaceContainerHigh.copy(alpha = 0.55f)
            emphasized -> colors.primary
            else -> if (colors.isDark) colors.surfaceContainerHigh else colors.surfaceContainer
        },
        animationSpec = singEffectSpring(),
        label = "actionBg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            !enabled -> colors.onSurfaceVariant.copy(alpha = 0.5f)
            emphasized -> colors.onPrimary
            else -> colors.onSurface
        },
        animationSpec = singEffectSpring(),
        label = "actionFg",
    )
    val shape = RoundedCornerShape(corner)
    Row(
        modifier = modifier
            .height(height)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(bg)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content(fg)
    }
}

internal object SingSliderScale {
    @JvmStatic
    fun fraction(x: Float, width: Float, inset: Float, steps: Int): Float {
        val track = (width - 2f * inset).coerceAtLeast(1f)
        val raw = ((x - inset) / track).coerceIn(0f, 1f)
        if (steps <= 0) return raw
        val segments = steps + 1
        return (raw * segments).roundToInt().toFloat() / segments
    }
}

/**
 * Material 3 Expressive Thick-Track Slider with vertical pill thumb & smooth drag/tap handling.
 */
@Composable
internal fun SingM3eSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-5f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    // Keep the gesture alive across recompositions, but dispatch to the current settings.
    val latestChange by rememberUpdatedState(onValueChange)
    val trackInset = 4.dp

    fun PointerInputScope.emitForX(x: Float) {
        val pad = trackInset.toPx()
        if (!enabled || size.width <= 2f * pad) return
        val next = SingSliderScale.fraction(x, size.width.toFloat(), pad, steps)
        latestChange(valueRange.start + next * span)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .pointerInput(enabled, valueRange, steps) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset -> emitForX(offset.x) }
            }
            .pointerInput(enabled, valueRange, steps) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    emitForX(change.position.x)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(28.dp)) {
            val cy = size.height / 2f
            val pad = trackInset.toPx()
            val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
            val thumbX = pad + usableW * fraction
            val activeH = 12.dp.toPx()
            val inactiveH = 6.dp.toPx()
            val gap = 6.dp.toPx()

            // Active thick track (left of thumb)
            val activeEnd = (thumbX - gap).coerceAtLeast(pad)
            if (activeEnd > pad + 1f) {
                drawRoundRect(
                    color = colors.primary,
                    topLeft = Offset(pad, cy - activeH / 2f),
                    size = Size(activeEnd - pad, activeH),
                    cornerRadius = CornerRadius(activeH / 2f, activeH / 2f),
                )
            }
            // Inactive track (right of thumb)
            val inactiveStart = (thumbX + gap).coerceAtMost(size.width - pad)
            if (size.width - pad > inactiveStart + 1f) {
                drawRoundRect(
                    color = colors.surfaceContainerHighest,
                    topLeft = Offset(inactiveStart, cy - inactiveH / 2f),
                    size = Size(size.width - pad - inactiveStart, inactiveH),
                    cornerRadius = CornerRadius(inactiveH / 2f, inactiveH / 2f),
                )
            }
            // Discrete stop dots (when stepped, e.g., CPU threads)
            if (steps > 0) {
                val segments = steps + 1
                val dotR = 1.6.dp.toPx()
                for (i in 0..segments) {
                    val dx = pad + usableW * (i.toFloat() / segments.toFloat())
                    if (kotlin.math.abs(dx - thumbX) > gap + 2.dp.toPx()) {
                        val dotColor = if (dx < thumbX) {
                            colors.onPrimary.copy(alpha = 0.65f)
                        } else {
                            colors.onSurfaceVariant.copy(alpha = 0.45f)
                        }
                        drawCircle(color = dotColor, radius = dotR, center = Offset(dx, cy))
                    }
                }
            }
            // Vertical M3E pill handle
            val handleW = 4.dp.toPx()
            val handleH = 26.dp.toPx()
            drawRoundRect(
                color = colors.primary,
                topLeft = Offset(thumbX - handleW / 2f, cy - handleH / 2f),
                size = Size(handleW, handleH),
                cornerRadius = CornerRadius(handleW / 2f, handleW / 2f),
            )
        }
    }
}

/**
 * Material 3 Expressive LinearWavyProgressIndicator (pure Canvas sine wave animation).
 */
@Composable
internal fun SingM3eWavyProgressBar(
    progress: Float?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val transition = rememberInfiniteTransition(label = "wavy")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1050, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "wavyPhase",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(10.dp),
    ) {
        val cy = size.height / 2f
        val strokeW = 3.2.dp.toPx()
        val amplitude = 2.6.dp.toPx()
        val wavelength = 22.dp.toPx()
        val clamped = progress?.coerceIn(0f, 1f) ?: 1f
        val activeEnd = size.width * clamped

        // Track for remaining portion
        if (progress != null && activeEnd < size.width - 4.dp.toPx()) {
            val trackStart = (activeEnd + 5.dp.toPx()).coerceAtMost(size.width)
            drawLine(
                color = colors.primary.copy(alpha = 0.22f),
                start = Offset(trackStart, cy),
                end = Offset(size.width, cy),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }

        // Animated wavy active line
        if (activeEnd > 2f) {
            val path = Path()
            val stepPx = 2.5f
            var x = 0f
            var first = true
            while (x <= activeEnd) {
                val angle = (x / wavelength) * (2.0 * PI).toFloat() - phase
                val edgeTaper = (x / 10f).coerceIn(0f, 1f) * ((activeEnd - x) / 10f).coerceIn(0f, 1f)
                val y = cy + sin(angle.toDouble()).toFloat() * amplitude * edgeTaper
                if (first) {
                    path.moveTo(x, y)
                    first = false
                } else {
                    path.lineTo(x, y)
                }
                x += stepPx
            }
            drawPath(
                path = path,
                color = colors.primary,
                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

/**
 * Material 3 Expressive Filter Chip.
 */
@Composable
internal fun SingM3eFilterChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    trailingIcon: (@Composable (Color) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val bg by animateColorAsState(
        targetValue = when {
            !selected -> colors.surfaceContainerHigh.copy(alpha = 0.72f)
            colors.isDynamic -> colors.primary
            else -> colors.primary.copy(alpha = 0.20f)
        },
        animationSpec = singEffectSpring(),
        label = "chipBg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            !selected -> colors.onSurface
            colors.isDynamic -> colors.onPrimary
            else -> colors.primary
        },
        animationSpec = singEffectSpring(),
        label = "chipFg",
    )
    val border by animateColorAsState(
        targetValue = when {
            !selected -> colors.outlineVariant.copy(alpha = 0.75f)
            colors.isDynamic -> Color.Transparent
            else -> colors.primary.copy(alpha = 0.45f)
        },
        animationSpec = singEffectSpring(),
        label = "chipBorder",
    )
    val corner by animateDpAsState(
        targetValue = if (selected) 16.dp else 10.dp,
        animationSpec = singSpatialSpring(),
        label = "chipCorner",
    )
    val shape = RoundedCornerShape(corner)

    Row(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = border, shape = shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        leadingIcon?.invoke(if (selected) fg else colors.onSurfaceVariant)
        SingText(
            text = label,
            color = fg,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
        trailingIcon?.invoke(if (selected) fg else colors.onSurfaceVariant)
    }
}

/**
 * Upstream-matched M3E Switch Setting Row with icon, title, subtitle, and M3E Switch.
 */
@Composable
internal fun SingSettingSwitchRow(
    icon: @Composable (Color) -> Unit,
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    val alpha = if (enabled) 1f else 0.40f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 18.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            icon(colors.onSurface.copy(alpha = alpha))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            SingText(
                text = title,
                color = colors.onSurface.copy(alpha = alpha),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (description.isNotBlank()) {
                SingText(
                    text = description,
                    color = colors.onSurfaceVariant.copy(alpha = alpha),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        SingM3eSwitch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
internal fun SingPipelineSpecRow(
    label: String,
    value: String,
    valueColor: Color = LocalSingM3eColors.current.onSurface,
    modifier: Modifier = Modifier,
) {
    val colors = LocalSingM3eColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SingText(
            text = label,
            color = colors.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(16.dp))
        SingText(
            text = value,
            color = valueColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.6f, fill = false),
        )
    }
}

// ===========================================================================
// Crisp Built-in Canvas Icons (zero external icon library dependency)
// ===========================================================================

@Composable
internal fun SingGlyphIcon(
    tint: Color,
    size: Dp = 22.dp,
    modifier: Modifier = Modifier,
    draw: DrawScope.(Color) -> Unit,
) {
    Canvas(modifier.size(size)) { draw(tint) }
}

@Composable
internal fun SingBackIcon(tint: Color, modifier: Modifier = Modifier) = SingGlyphIcon(tint, 22.dp, modifier) { c ->
    val s = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawLine(c, Offset(size.width * 0.80f, size.height * 0.50f), Offset(size.width * 0.22f, size.height * 0.50f), s.width, StrokeCap.Round)
    val p = Path().apply {
        moveTo(size.width * 0.46f, size.height * 0.24f)
        lineTo(size.width * 0.20f, size.height * 0.50f)
        lineTo(size.width * 0.46f, size.height * 0.76f)
    }
    drawPath(p, c, style = s)
}

@Composable
internal fun SingChevronRightIcon(tint: Color, modifier: Modifier = Modifier) = SingGlyphIcon(tint, 18.dp, modifier) { c ->
    val s = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p = Path().apply {
        moveTo(size.width * 0.36f, size.height * 0.22f)
        lineTo(size.width * 0.66f, size.height * 0.50f)
        lineTo(size.width * 0.36f, size.height * 0.78f)
    }
    drawPath(p, c, style = s)
}

@Composable
internal fun SingChevronDownIcon(tint: Color, modifier: Modifier = Modifier) = SingGlyphIcon(tint, 18.dp, modifier) { c ->
    val s = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p = Path().apply {
        moveTo(size.width * 0.22f, size.height * 0.36f)
        lineTo(size.width * 0.50f, size.height * 0.66f)
        lineTo(size.width * 0.78f, size.height * 0.36f)
    }
    drawPath(p, c, style = s)
}

@Composable
internal fun SingCheckIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val s = Stroke(width = 2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p = Path().apply {
        moveTo(this@SingGlyphIcon.size.width * 0.18f, this@SingGlyphIcon.size.height * 0.52f)
        lineTo(this@SingGlyphIcon.size.width * 0.40f, this@SingGlyphIcon.size.height * 0.74f)
        lineTo(this@SingGlyphIcon.size.width * 0.82f, this@SingGlyphIcon.size.height * 0.28f)
    }
    drawPath(p, c, style = s)
}

@Composable
internal fun SingXMarkIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = 2.1.dp.toPx()
    drawLine(c, Offset(this.size.width * 0.24f, this.size.height * 0.24f), Offset(this.size.width * 0.76f, this.size.height * 0.76f), w, StrokeCap.Round)
    drawLine(c, Offset(this.size.width * 0.76f, this.size.height * 0.24f), Offset(this.size.width * 0.24f, this.size.height * 0.76f), w, StrokeCap.Round)
}

@Composable
internal fun SingWarningIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val s = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p = Path().apply {
        moveTo(this@SingGlyphIcon.size.width * 0.50f, this@SingGlyphIcon.size.height * 0.16f)
        lineTo(this@SingGlyphIcon.size.width * 0.86f, this@SingGlyphIcon.size.height * 0.82f)
        lineTo(this@SingGlyphIcon.size.width * 0.14f, this@SingGlyphIcon.size.height * 0.82f)
        close()
    }
    drawPath(p, c, style = s)
    drawLine(c, Offset(this.size.width * 0.50f, this.size.height * 0.40f), Offset(this.size.width * 0.50f, this.size.height * 0.60f), 1.9.dp.toPx(), StrokeCap.Round)
    drawCircle(c, radius = 1.2.dp.toPx(), center = Offset(this.size.width * 0.50f, this.size.height * 0.71f))
}

@Composable
internal fun SingNeuralIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val lw = 1.5.dp.toPx()
    val pts = listOf(
        Offset(w * 0.22f, h * 0.30f),
        Offset(w * 0.22f, h * 0.70f),
        Offset(w * 0.52f, h * 0.20f),
        Offset(w * 0.52f, h * 0.50f),
        Offset(w * 0.52f, h * 0.80f),
        Offset(w * 0.82f, h * 0.50f),
    )
    for (i in 0..1) {
        for (j in 2..4) drawLine(c.copy(alpha = 0.65f), pts[i], pts[j], lw)
    }
    for (j in 2..4) drawLine(c.copy(alpha = 0.65f), pts[j], pts[5], lw)
    pts.forEach { drawCircle(c, radius = 2.3.dp.toPx(), center = it) }
}

@Composable
internal fun SingMicIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawRoundRect(
        color = c,
        topLeft = Offset(w * 0.35f, h * 0.14f),
        size = Size(w * 0.30f, h * 0.44f),
        cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
        style = Stroke(width = sw),
    )
    drawArc(
        color = c,
        startAngle = 0f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(w * 0.22f, h * 0.32f),
        size = Size(w * 0.56f, h * 0.42f),
        style = Stroke(width = sw, cap = StrokeCap.Round),
    )
    drawLine(c, Offset(w * 0.50f, h * 0.74f), Offset(w * 0.50f, h * 0.88f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.34f, h * 0.88f), Offset(w * 0.66f, h * 0.88f), sw, StrokeCap.Round)
}

@Composable
internal fun SingMusicIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawLine(c, Offset(w * 0.36f, h * 0.72f), Offset(w * 0.36f, h * 0.24f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.76f, h * 0.64f), Offset(w * 0.76f, h * 0.18f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.36f, h * 0.24f), Offset(w * 0.76f, h * 0.18f), sw * 1.15f, StrokeCap.Round)
    drawCircle(c, radius = 2.8.dp.toPx(), center = Offset(w * 0.27f, h * 0.74f))
    drawCircle(c, radius = 2.8.dp.toPx(), center = Offset(w * 0.67f, h * 0.66f))
}

@Composable
internal fun SingPreserveSideIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.9.dp.toPx()
    drawLine(c, Offset(w * 0.20f, h * 0.28f), Offset(w * 0.20f, h * 0.72f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.36f, h * 0.18f), Offset(w * 0.36f, h * 0.82f), sw, StrokeCap.Round)
    drawLine(c.copy(alpha = 0.35f), Offset(w * 0.50f, h * 0.38f), Offset(w * 0.50f, h * 0.62f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.64f, h * 0.18f), Offset(w * 0.64f, h * 0.82f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.80f, h * 0.28f), Offset(w * 0.80f, h * 0.72f), sw, StrokeCap.Round)
}

@Composable
internal fun SingSliderIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawLine(c, Offset(w * 0.16f, h * 0.32f), Offset(w * 0.84f, h * 0.32f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.16f, h * 0.68f), Offset(w * 0.84f, h * 0.68f), sw, StrokeCap.Round)
    drawCircle(c, radius = 3.dp.toPx(), center = Offset(w * 0.64f, h * 0.32f))
    drawCircle(c, radius = 3.dp.toPx(), center = Offset(w * 0.36f, h * 0.68f))
}

@Composable
internal fun SingWaveIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.9.dp.toPx()
    val path = Path().apply {
        moveTo(w * 0.14f, h * 0.52f)
        cubicTo(w * 0.30f, h * 0.16f, w * 0.44f, h * 0.86f, w * 0.58f, h * 0.50f)
        cubicTo(w * 0.68f, h * 0.26f, w * 0.78f, h * 0.70f, w * 0.88f, h * 0.46f)
    }
    drawPath(path, c, style = Stroke(width = sw, cap = StrokeCap.Round))
}

@Composable
internal fun SingCpuIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.7.dp.toPx()
    drawRoundRect(c, Offset(w * 0.26f, h * 0.26f), Size(w * 0.48f, h * 0.48f), CornerRadius(3.dp.toPx(), 3.dp.toPx()), style = Stroke(sw))
    drawRoundRect(c.copy(alpha = 0.45f), Offset(w * 0.39f, h * 0.39f), Size(w * 0.22f, h * 0.22f), CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()))
    for (p in listOf(0.38f, 0.62f)) {
        drawLine(c, Offset(w * p, h * 0.12f), Offset(w * p, h * 0.25f), sw, StrokeCap.Round)
        drawLine(c, Offset(w * p, h * 0.75f), Offset(w * p, h * 0.88f), sw, StrokeCap.Round)
        drawLine(c, Offset(w * 0.12f, h * p), Offset(w * 0.25f, h * p), sw, StrokeCap.Round)
        drawLine(c, Offset(w * 0.75f, h * p), Offset(w * 0.88f, h * p), sw, StrokeCap.Round)
    }
}

@Composable
internal fun SingEcoIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    val leaf = Path().apply {
        moveTo(w * 0.22f, h * 0.78f)
        cubicTo(w * 0.20f, h * 0.34f, w * 0.48f, h * 0.18f, w * 0.82f, h * 0.20f)
        cubicTo(w * 0.82f, h * 0.56f, w * 0.62f, h * 0.80f, w * 0.22f, h * 0.78f)
        close()
    }
    drawPath(leaf, c, style = Stroke(width = sw, join = StrokeJoin.Round))
    drawLine(c, Offset(w * 0.22f, h * 0.78f), Offset(w * 0.58f, h * 0.44f), sw * 0.85f, StrokeCap.Round)
}

@Composable
internal fun SingLayersIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.7.dp.toPx()
    val top = Path().apply {
        moveTo(w * 0.50f, h * 0.18f)
        lineTo(w * 0.84f, h * 0.36f)
        lineTo(w * 0.50f, h * 0.54f)
        lineTo(w * 0.16f, h * 0.36f)
        close()
    }
    drawPath(top, c, style = Stroke(sw, join = StrokeJoin.Round))
    val mid = Path().apply {
        moveTo(w * 0.18f, h * 0.54f)
        lineTo(w * 0.50f, h * 0.70f)
        lineTo(w * 0.82f, h * 0.54f)
    }
    drawPath(mid, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    val bot = Path().apply {
        moveTo(w * 0.18f, h * 0.70f)
        lineTo(w * 0.50f, h * 0.86f)
        lineTo(w * 0.82f, h * 0.70f)
    }
    drawPath(bot, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
internal fun SingGridIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val box = w * 0.26f
    val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
    drawRoundRect(c, Offset(w * 0.18f, h * 0.18f), Size(box, box), r)
    drawRoundRect(c.copy(alpha = 0.45f), Offset(w * 0.56f, h * 0.18f), Size(box, box), r)
    drawRoundRect(c.copy(alpha = 0.45f), Offset(w * 0.18f, h * 0.56f), Size(box, box), r)
    drawRoundRect(c, Offset(w * 0.56f, h * 0.56f), Size(box, box), r)
}

@Composable
internal fun SingDownloadIcon(tint: Color, size: Dp = 18.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawLine(c, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.66f), sw, StrokeCap.Round)
    val arrow = Path().apply {
        moveTo(w * 0.30f, h * 0.48f)
        lineTo(w * 0.50f, h * 0.68f)
        lineTo(w * 0.70f, h * 0.48f)
    }
    drawPath(arrow, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawLine(c, Offset(w * 0.22f, h * 0.84f), Offset(w * 0.78f, h * 0.84f), sw, StrokeCap.Round)
}

@Composable
internal fun SingTrashIcon(tint: Color, size: Dp = 18.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.6.dp.toPx()
    drawLine(c, Offset(w * 0.20f, h * 0.28f), Offset(w * 0.80f, h * 0.28f), sw, StrokeCap.Round)
    drawLine(c, Offset(w * 0.38f, h * 0.18f), Offset(w * 0.62f, h * 0.18f), sw, StrokeCap.Round)
    val body = Path().apply {
        moveTo(w * 0.28f, h * 0.28f)
        lineTo(w * 0.33f, h * 0.82f)
        lineTo(w * 0.67f, h * 0.82f)
        lineTo(w * 0.72f, h * 0.28f)
    }
    drawPath(body, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
internal fun SingShieldCheckIcon(tint: Color, size: Dp = 18.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.7.dp.toPx()
    val shield = Path().apply {
        moveTo(w * 0.50f, h * 0.14f)
        lineTo(w * 0.82f, h * 0.26f)
        lineTo(w * 0.82f, h * 0.52f)
        cubicTo(w * 0.82f, h * 0.72f, w * 0.66f, h * 0.82f, w * 0.50f, h * 0.88f)
        cubicTo(w * 0.34f, h * 0.82f, w * 0.18f, h * 0.72f, w * 0.18f, h * 0.52f)
        lineTo(w * 0.18f, h * 0.26f)
        close()
    }
    drawPath(shield, c, style = Stroke(sw, join = StrokeJoin.Round))
    val chk = Path().apply {
        moveTo(w * 0.34f, h * 0.51f)
        lineTo(w * 0.46f, h * 0.63f)
        lineTo(w * 0.68f, h * 0.39f)
    }
    drawPath(chk, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
internal fun SingRefreshIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawArc(
        color = c,
        startAngle = -50f,
        sweepAngle = 290f,
        useCenter = false,
        topLeft = Offset(w * 0.20f, h * 0.20f),
        size = Size(w * 0.60f, h * 0.60f),
        style = Stroke(width = sw, cap = StrokeCap.Round),
    )
    val arrow = Path().apply {
        moveTo(w * 0.62f, h * 0.18f)
        lineTo(w * 0.78f, h * 0.24f)
        lineTo(w * 0.72f, h * 0.40f)
    }
    drawPath(arrow, c, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
internal fun SingInfoIcon(tint: Color, size: Dp = 20.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.7.dp.toPx()
    drawCircle(c, radius = w * 0.38f, style = Stroke(sw))
    drawCircle(c, radius = 1.2.dp.toPx(), center = Offset(w * 0.50f, h * 0.34f))
    drawLine(c, Offset(w * 0.50f, h * 0.46f), Offset(w * 0.50f, h * 0.68f), sw, StrokeCap.Round)
}

@Composable
internal fun SingSpeedometerIcon(tint: Color, size: Dp = 22.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val sw = 1.8.dp.toPx()
    drawArc(
        color = c,
        startAngle = 150f,
        sweepAngle = 240f,
        useCenter = false,
        topLeft = Offset(w * 0.16f, h * 0.20f),
        size = Size(w * 0.68f, h * 0.68f),
        style = Stroke(width = sw, cap = StrokeCap.Round),
    )
    drawLine(c, Offset(w * 0.50f, h * 0.56f), Offset(w * 0.70f, h * 0.38f), sw, StrokeCap.Round)
    drawCircle(c, radius = 2.dp.toPx(), center = Offset(w * 0.50f, h * 0.56f))
}

@Composable
internal fun SingGitHubIcon(tint: Color, size: Dp = 24.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val sx = this.size.width / 24f
    val sy = this.size.height / 24f
    val path = Path().apply {
        moveTo(12f * sx, 2f * sy)
        cubicTo(6.48f * sx, 2f * sy, 2f * sx, 6.58f * sy, 2f * sx, 12.26f * sy)
        cubicTo(2f * sx, 16.79f * sy, 4.87f * sx, 20.63f * sy, 8.84f * sx, 21.99f * sy)
        cubicTo(9.34f * sx, 22.08f * sy, 9.52f * sx, 21.77f * sy, 9.52f * sx, 21.50f * sy)
        cubicTo(9.52f * sx, 21.26f * sy, 9.51f * sx, 20.46f * sy, 9.51f * sx, 19.61f * sy)
        cubicTo(6.73f * sx, 20.23f * sy, 6.14f * sx, 18.41f * sy, 6.14f * sx, 18.41f * sy)
        cubicTo(5.68f * sx, 17.23f * sy, 5.03f * sx, 16.92f * sy, 5.03f * sx, 16.92f * sy)
        cubicTo(4.12f * sx, 16.29f * sy, 5.10f * sx, 16.30f * sy, 5.10f * sx, 16.30f * sy)
        cubicTo(6.10f * sx, 16.37f * sy, 6.63f * sx, 17.36f * sy, 6.63f * sx, 17.36f * sy)
        cubicTo(7.52f * sx, 18.92f * sy, 8.97f * sx, 18.47f * sy, 9.54f * sx, 18.21f * sy)
        cubicTo(9.63f * sx, 17.55f * sy, 9.89f * sx, 17.10f * sy, 10.18f * sx, 16.84f * sy)
        cubicTo(7.96f * sx, 16.58f * sy, 5.62f * sx, 15.70f * sy, 5.62f * sx, 11.77f * sy)
        cubicTo(5.62f * sx, 10.65f * sy, 6.01f * sx, 9.74f * sy, 6.65f * sx, 9.02f * sy)
        cubicTo(6.55f * sx, 8.76f * sy, 6.20f * sx, 7.72f * sy, 6.75f * sx, 6.31f * sy)
        cubicTo(6.75f * sx, 6.31f * sy, 7.59f * sx, 6.03f * sy, 9.50f * sx, 7.36f * sy)
        cubicTo(10.30f * sx, 7.13f * sy, 11.15f * sx, 7.02f * sy, 12.00f * sx, 7.02f * sy)
        cubicTo(12.85f * sx, 7.02f * sy, 13.70f * sx, 7.13f * sy, 14.50f * sx, 7.36f * sy)
        cubicTo(16.41f * sx, 6.03f * sy, 17.25f * sx, 6.31f * sy, 17.25f * sx, 6.31f * sy)
        cubicTo(17.80f * sx, 7.72f * sy, 17.45f * sx, 8.76f * sy, 17.35f * sx, 9.02f * sy)
        cubicTo(17.99f * sx, 9.74f * sy, 18.38f * sx, 10.65f * sy, 18.38f * sx, 11.77f * sy)
        cubicTo(18.38f * sx, 15.71f * sy, 16.04f * sx, 16.58f * sy, 13.81f * sx, 16.83f * sy)
        cubicTo(14.17f * sx, 17.15f * sy, 14.49f * sx, 17.78f * sy, 14.49f * sx, 18.75f * sy)
        cubicTo(14.49f * sx, 20.13f * sy, 14.48f * sx, 21.24f * sy, 14.48f * sx, 21.50f * sy)
        cubicTo(14.48f * sx, 21.77f * sy, 14.66f * sx, 22.09f * sy, 15.17f * sx, 21.99f * sy)
        cubicTo(19.14f * sx, 20.63f * sy, 22f * sx, 16.79f * sy, 22f * sx, 12.26f * sy)
        cubicTo(22f * sx, 6.58f * sy, 17.52f * sx, 2f * sy, 12f * sx, 2f * sy)
        close()
    }
    drawPath(path = path, color = c)
}

@Composable
internal fun SingExternalLinkIcon(tint: Color, size: Dp = 18.dp, modifier: Modifier = Modifier) = SingGlyphIcon(tint, size, modifier) { c ->
    val w = this.size.width
    val h = this.size.height
    val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val boxPath = Path().apply {
        moveTo(w * 0.56f, h * 0.22f)
        lineTo(w * 0.22f, h * 0.22f)
        lineTo(w * 0.22f, h * 0.78f)
        lineTo(w * 0.78f, h * 0.78f)
        lineTo(w * 0.78f, h * 0.44f)
    }
    drawPath(path = boxPath, color = c, style = stroke)
    val arrowHead = Path().apply {
        moveTo(w * 0.56f, h * 0.18f)
        lineTo(w * 0.82f, h * 0.18f)
        lineTo(w * 0.82f, h * 0.44f)
    }
    drawPath(path = arrowHead, color = c, style = stroke)
    drawLine(c, Offset(w * 0.48f, h * 0.52f), Offset(w * 0.81f, h * 0.19f), 1.7.dp.toPx(), StrokeCap.Round)
}
