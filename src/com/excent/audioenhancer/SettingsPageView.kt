package com.excent.audioenhancer

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.nav.runtime.NavProgrammaticEasing
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

private const val SETTINGS_WIDE_WIDTH_DP = 600

/**
 * Standalone fullscreen settings window attached to the host Activity token.
 * Owns its own ComponentDialog AndroidX view-tree owners, theme synchronization,
 * back handling, and deterministic disposal.
 */
internal class SettingsPageWindow private constructor(
    private val dialog: ComponentDialog,
    private val composeView: ComposeView,
    private val backCallback: OnBackPressedCallback,
    private val visible: androidx.compose.runtime.MutableState<Boolean>,
    private val onClosed: () -> Unit,
) {
    private var released = false

    val isShowing: Boolean
        get() = !released && dialog.isShowing

    /** User-initiated return to the home page with Miuix pop transition. */
    fun requestClose() {
        if (released) return
        if (!dialog.isShowing) {
            closeImmediately()
            return
        }
        visible.value = false
    }

    /** Immediate teardown for session close / host detach without waiting for animation. */
    fun closeImmediately() {
        if (released) return
        visible.value = false
        runCatching {
            if (dialog.isShowing) dialog.dismiss()
        }
        release()
    }

    private fun release() {
        if (released) return
        released = true
        backCallback.remove()
        runCatching { composeView.disposeComposition() }
        onClosed()
    }

    companion object {
        fun open(
            context: Context,
            title: String,
            onClosed: () -> Unit,
            content: @Composable (bottomPadding: Dp, scrollBehavior: ScrollBehavior, wide: Boolean) -> Unit,
        ): SettingsPageWindow? {
            val activity = findHostActivity(context) ?: return null
            if (activity.isFinishing || activity.isDestroyed) return null

            val activityReference = WeakReference(activity)
            val initialConfig = Configuration(activity.resources.configuration)
            val dark = isDarkConfiguration(initialConfig)
            val theme = if (dark) {
                android.R.style.Theme_Material_NoActionBar
            } else {
                android.R.style.Theme_Material_Light_NoActionBar
            }
            val dialogContext = object : ContextWrapper(activity) {
                override fun getClassLoader(): ClassLoader =
                    ComposeView::class.java.classLoader ?: super.getClassLoader()
            }
            val dialog = ComponentDialog(dialogContext, theme)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setOwnerActivity(activity)
            dialog.setCanceledOnTouchOutside(false)

            val visible = mutableStateOf(true)
            val configuration = mutableStateOf(initialConfig)
            var windowHandle: SettingsPageWindow? = null
            val requestBack: () -> Unit = { windowHandle?.requestClose() }

            val backCallback = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (visible.value) requestBack()
                }
            }.also { dialog.onBackPressedDispatcher.addCallback(it) }

            val composeView = ComposeView(dialog.context).apply {
                id = View.generateViewId()
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
                setContent {
                    val effective = configuration.value
                    val themeController = remember { ThemeController(ColorSchemeMode.System) }
                    CompositionLocalProvider(
                        LocalConfiguration provides effective,
                        LocalDensity provides Density(effective.densityDpi / 160f, effective.fontScale),
                        LocalLayoutDirection provides if (effective.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                            LayoutDirection.Rtl
                        } else {
                            LayoutDirection.Ltr
                        },
                    ) {
                        MiuixTheme(controller = themeController) {
                            val progress = remember { Animatable(0f) }
                            val showing = visible.value
                            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                            LaunchedEffect(showing) {
                                progress.animateTo(
                                    targetValue = if (showing) 1f else 0f,
                                    animationSpec = tween(500, easing = NavProgrammaticEasing),
                                )
                                if (!showing) {
                                    runCatching { dialog.dismiss() }
                                }
                            }
                            Box(
                                Modifier.fillMaxSize().drawBehind {
                                    drawRect(Color.Black.copy(alpha = 0.16f * progress.value))
                                },
                            ) {
                                Box(
                                    Modifier.fillMaxSize().graphicsLayer {
                                        val direction = if (rtl) -1f else 1f
                                        translationX = (direction * (1f - progress.value) * size.width)
                                            .roundToInt()
                                            .toFloat()
                                    },
                                ) {
                                    SettingsWindowScaffold(
                                        title = title,
                                        onBack = requestBack,
                                        content = content,
                                    )
                                }
                                if (!showing) {
                                    Box(Modifier.matchParentSize().pointerInput(Unit) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                            }
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }

            val root = object : FrameLayout(dialog.context) {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    val currentActivity = activityReference.get()
                    val effective = currentActivity?.resources?.configuration?.let(::Configuration)
                        ?: Configuration(newConfig)
                    configuration.value = effective
                    super.onConfigurationChanged(newConfig)
                    configureSettingsDialogWindow(dialog, isDarkConfiguration(effective))
                }
            }.apply {
                addView(
                    composeView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

            val handle = SettingsPageWindow(
                dialog = dialog,
                composeView = composeView,
                backCallback = backCallback,
                visible = visible,
                onClosed = onClosed,
            )
            windowHandle = handle

            dialog.setContentView(
                root,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            configureSettingsDialogWindow(dialog, dark)
            dialog.setOnShowListener {
                val currentDark = activityReference.get()
                    ?.resources
                    ?.configuration
                    ?.let(::isDarkConfiguration)
                    ?: dark
                configureSettingsDialogWindow(dialog, currentDark)
            }
            dialog.setOnDismissListener {
                handle.release()
            }

            return runCatching {
                dialog.show()
                handle
            }.getOrElse {
                handle.release()
                null
            }
        }
    }
}

@Composable
private fun SettingsWindowScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (bottomPadding: Dp, scrollBehavior: ScrollBehavior, wide: Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= SETTINGS_WIDE_WIDTH_DP.dp
        val scrollBehavior = MiuixScrollBehavior()
        val navigation: @Composable () -> Unit = {
            SettingsBackButton(onClick = onBack)
        }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MiuixTheme.colorScheme.surface,
            topBar = {
                if (wide) {
                    SmallTopAppBar(
                        title = title,
                        modifier = Modifier.fillMaxWidth(),
                        navigationIcon = navigation,
                        scrollBehavior = scrollBehavior,
                    )
                } else {
                    TopAppBar(
                        title = title,
                        largeTitle = title,
                        navigationIcon = navigation,
                        scrollBehavior = scrollBehavior,
                    )
                }
            },
        ) { padding ->
            val direction = LocalLayoutDirection.current
            val viewportPadding = PaddingValues(
                start = padding.calculateStartPadding(direction),
                top = padding.calculateTopPadding(),
                end = padding.calculateEndPadding(direction),
            )
            Box(
                Modifier.fillMaxSize()
                    .padding(viewportPadding)
                    .consumeWindowInsets(padding)
                    .imePadding(),
            ) {
                content(padding.calculateBottomPadding(), scrollBehavior, wide)
            }
        }
    }
}

@Composable
private fun SettingsBackButton(onClick: () -> Unit) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics {
            contentDescription = "返回"
            role = Role.Button
        },
    ) {
        Icon(
            imageVector = SettingsBackIconVector,
            contentDescription = null,
            modifier = Modifier.size(24.dp).then(
                if (rtl) Modifier.graphicsLayer { scaleX = -1f } else Modifier,
            ),
            tint = MiuixTheme.colorScheme.onBackground,
        )
    }
}

private val SettingsBackIconVector: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "SettingsBackIcon",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = addPathNodes("M19.5 12H4.5 M11 5.5 4.5 12 11 18.5"),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.75f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

internal fun findHostActivity(context: Context): Activity? {
    var current: Context? = context
    var hops = 0
    while (current != null && hops++ < 16) {
        if (current is Activity) return current
        val next = (current as? ContextWrapper)?.baseContext
        if (next === current) break
        current = next
    }
    return null
}

private fun isDarkConfiguration(configuration: Configuration): Boolean =
    (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

@Suppress("DEPRECATION")
private fun configureSettingsDialogWindow(dialog: ComponentDialog, dark: Boolean) {
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        clearFlags(
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION,
        )
        setDimAmount(0f)
        setWindowAnimations(0)
        addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        statusBarColor = android.graphics.Color.TRANSPARENT
        navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 28) {
            navigationBarDividerColor = android.graphics.Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 29) {
            isStatusBarContrastEnforced = false
            isNavigationBarContrastEnforced = false
        }
        WindowCompat.setDecorFitsSystemWindows(this, false)
        WindowCompat.getInsetsController(this, decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}
