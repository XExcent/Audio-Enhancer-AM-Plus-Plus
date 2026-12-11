package com.excent.audioenhancer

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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

private const val SETTINGS_WIDE_WIDTH_DP = 600

private object SettingsWindowRootKey : NavKey
private data class SettingsWindowPageKey(val id: Long, val modelSelection: Boolean = false) : NavKey

private val nextWindowPageId = AtomicLong(0L)

/**
 * Standalone fullscreen settings window attached to the host Activity token.
 * Owns its own ComponentDialog AndroidX view-tree owners, Miuix NavDisplay predictive back,
 * theme synchronization, and deterministic disposal.
 */
internal class SettingsPageWindow private constructor(
    private val dialog: ComponentDialog,
    private val composeView: ComposeView,
    private val backCallback: OnBackPressedCallback,
    private val popRequested: androidx.compose.runtime.MutableState<Boolean>,
    private val pageEntered: androidx.compose.runtime.MutableState<Boolean>,
    private val hasPushedPage: () -> Boolean,
    private val popPushedPage: () -> Unit,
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
        if (popRequested.value) return
        popRequested.value = true
        if (hasPushedPage()) {
            popPushedPage()
        } else if (!pageEntered.value) {
            runCatching { dialog.dismiss() }
        }
    }

    /** Immediate teardown for session close / host detach without waiting for animation. */
    fun closeImmediately() {
        if (released) return
        popRequested.value = true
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
            customContent: (@Composable (bottomPadding: Dp, onBack: () -> Unit, modelSelection: Boolean, openModelSelection: () -> Unit) -> Unit)? = null,
            content: @Composable (bottomPadding: Dp, nestedScroll: NestedScrollConnection, wide: Boolean) -> Unit = { _, _, _ -> },
        ): SettingsPageWindow? {
            val activity = PlayerBadgeResources.findActivity(context) ?: return null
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

            val backStack = navBackStackOf().apply { add(SettingsWindowRootKey) }
            val pageKey = SettingsWindowPageKey(nextWindowPageId.incrementAndGet())
            val popRequested = mutableStateOf(false)
            val pageEntered = mutableStateOf(false)
            val configuration = mutableStateOf(initialConfig)
            var windowHandle: SettingsPageWindow? = null
            val requestBack: () -> Unit = {
                if (!popRequested.value && backStack.lastOrNull() == pageKey.copy(modelSelection = true)) {
                    backStack.removeAt(backStack.lastIndex)
                } else {
                    windowHandle?.requestClose()
                }
            }

            // Fallback callback sits below NavDisplay's PredictiveBackHandlerWithSessions while backStack.size > 1,
            // and absorbs stray back presses during exit settle so the pop transition cannot be cut off.
            val backCallback = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!popRequested.value) {
                        requestBack()
                    }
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
                            val swipeDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
                                NavSwipeDirection.RightToLeft
                            } else {
                                NavSwipeDirection.LeftToRight
                            }
                            LaunchedEffect(Unit) {
                                if (!popRequested.value && backStack.size == 1) {
                                    pageEntered.value = true
                                    backStack.add(pageKey)
                                } else if (popRequested.value) {
                                    runCatching {
                                        if (dialog.isShowing) dialog.dismiss()
                                    }
                                }
                            }
                            val closing = popRequested.value
                            val stackCount = backStack.size
                            LaunchedEffect(closing, stackCount) {
                                if (closing && stackCount <= 1) {
                                    delay(700L)
                                    runCatching {
                                        if (dialog.isShowing) dialog.dismiss()
                                    }
                                }
                            }
                            NavDisplay(
                                backStack = backStack,
                                modifier = Modifier.fillMaxSize(),
                                onBack = requestBack,
                                transition = NavTransitions.MiuixDefault,
                            ) {
                                entry<SettingsWindowRootKey> {
                                    Box(Modifier.fillMaxSize())
                                }
                                entry<SettingsWindowPageKey>(
                                    swipeDismiss = if (customContent != null) NavSwipeDirection.None else swipeDirection,
                                ) { page ->
                                    DisposableEffect(Unit) {
                                        onDispose {
                                            if (popRequested.value) {
                                                runCatching {
                                                    if (dialog.isShowing) dialog.dismiss()
                                                }
                                            }
                                        }
                                    }
                                    Box(Modifier.fillMaxSize()) {
                                        if (customContent != null) {
                                            val navBottom = WindowInsets.navigationBars
                                                .asPaddingValues()
                                                .calculateBottomPadding()
                                            Box(
                                                Modifier
                                                    .fillMaxSize()
                                                    .imePadding(),
                                            ) {
                                                customContent(navBottom, { if (backStack.lastOrNull() == page) requestBack() }, page.modelSelection) {
                                                    if (!popRequested.value && backStack.lastOrNull() == pageKey) {
                                                        backStack.add(pageKey.copy(modelSelection = true))
                                                    }
                                                }
                                            }
                                        } else {
                                            SettingsWindowScaffold(
                                                title = title,
                                                onBack = requestBack,
                                                content = content,
                                            )
                                        }
                                        if (popRequested.value) {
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
                popRequested = popRequested,
                pageEntered = pageEntered,
                hasPushedPage = { backStack.size > 1 },
                popPushedPage = {
                    if (backStack.size > 1) {
                        backStack.removeAt(backStack.lastIndex)
                    }
                },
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

@Stable
private class SettingsTopBarState {
    var scrollOffset by mutableFloatStateOf(0f)
    val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset = Offset.Zero
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            scrollOffset = (scrollOffset - consumed.y).coerceIn(0f, 160f)
            return Offset.Zero
        }
    }
    val collapseFraction: Float get() = (scrollOffset / 120f).coerceIn(0f, 1f)
}

@Composable
private fun SettingsTopBar(
    title: String,
    wide: Boolean,
    state: SettingsTopBarState,
    onBack: () -> Unit,
) {
    val fraction = if (wide) 1f else state.collapseFraction
    val onSurface = MiuixTheme.colorScheme.onSurface
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MiuixTheme.colorScheme.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsBackButton(onClick = onBack)
            if (wide || fraction > 0.35f) {
                val titleAlpha = if (wide) 1f else ((fraction - 0.35f) / 0.65f).coerceIn(0f, 1f)
                BasicText(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 6.dp, end = 12.dp)
                        .graphicsLayer { alpha = titleAlpha },
                    style = TextStyle(
                        color = onSurface,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }
        if (!wide && fraction < 1f) {
            val expandFraction = 1f - fraction
            BasicText(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        top = (4f * expandFraction).dp,
                        bottom = (14f * expandFraction).dp,
                    )
                    .graphicsLayer { alpha = expandFraction },
                style = TextStyle(
                    color = onSurface,
                    fontSize = (28f - 4f * fraction).sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
        }
    }
}

@Composable
private fun SettingsWindowScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (bottomPadding: Dp, nestedScroll: NestedScrollConnection, wide: Boolean) -> Unit,
) {
    val wide = LocalConfiguration.current.screenWidthDp >= SETTINGS_WIDE_WIDTH_DP
    val topBarState = remember { SettingsTopBarState() }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MiuixTheme.colorScheme.surface,
        topBar = { SettingsTopBar(title = title, wide = wide, state = topBarState, onBack = onBack) },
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
            content(padding.calculateBottomPadding(), topBarState.nestedScrollConnection, wide)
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
