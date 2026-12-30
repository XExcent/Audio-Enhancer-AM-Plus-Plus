package com.excent.audioenhancer.host;

import android.content.res.Resources;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;
import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.function.Predicate;

/**
 * Host Anti-Corruption Layer for suppressing Apple Music Android's standalone {@code karaoke_badge}
 * ON/OFF glow reminder ({@code PlayerLyricsViewFragment.C2(VocalAttenuationControl$d)}) so the
 * iOS 17.7 Sing badge lifecycle can own the quality-badge slot without double-glowing or flashing
 * "Sing Off". Fails open cleanly if the host method signature is absent.
 */
public final class SingBadgeHost {
    private static final String LYRICS_FRAGMENT =
            "com.apple.android.music.player.fragment.PlayerLyricsViewFragment";
    private static final String SING_STATE =
            "com.apple.android.music.common.views.VocalAttenuationControl$d";
    public static final int FALLBACK_BASE_COLOR = 0x73FFFFFF;

    private SingBadgeHost() {}

    /**
     * Installs a non-exclusive before-hook on {@code PlayerLyricsViewFragment.C2} for ON/OFF state
     * notifications only (leaving DRAGGING and unknown states untouched). Fails open (never blocks
     * the host's native reminder) when the root view lacks bindable {@code karaoke_badge} /
     * {@code karaoke_badge_text} controls or {@code onTakeoverToggle} returns {@code false}.
     */
    public static PluginRegistration installNativeBadgeTakeover(
            ClassLoader loader,
            PluginHooks hooks,
            String hostPackage,
            Predicate<View> onTakeoverToggle) {
        try {
            Class<?> fragment = Class.forName(LYRICS_FRAGMENT, false, loader);
            Class<?> stateEnum = Class.forName(SING_STATE, false, loader);
            if (!stateEnum.isEnum()) return null;

            Method updater = resolveBadgeUpdater(fragment, stateEnum);
            Method getView = fragment.getMethod("getView");
            if (updater == null || !View.class.isAssignableFrom(getView.getReturnType())) {
                return null;
            }

            return hooks.hook(updater, false, new PluginHook() {
                @Override
                public void before(PluginCall call) {
                    if (Looper.myLooper() != Looper.getMainLooper()) return;
                    Object receiver = call.getReceiver();
                    if (!fragment.isInstance(receiver)) return;
                    Object[] args = call.getArguments();
                    if (args == null || args.length == 0 || !stateEnum.isInstance(args[0])) return;
                    String mode = ((Enum<?>) args[0]).name();
                    if (!"ON".equals(mode) && !"OFF".equals(mode)) return;

                    View root = null;
                    try {
                        Object v = getView.invoke(receiver);
                        if (v instanceof View view) root = view;
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}

                    if (root == null || onTakeoverToggle == null || !hasBindableBadgeViews(root, hostPackage)) {
                        return;
                    }
                    boolean bound = false;
                    try {
                        bound = onTakeoverToggle.test(root);
                    } catch (RuntimeException ignored) {}
                    if (!bound) return;

                    clearHostKaraokeBadge(root, hostPackage);
                    // Suppress only the standalone ON/OFF karaoke_badge animation; the surrounding
                    // click/controller path still updates vocals, tips, and telemetry normally.
                    call.returnResult(null);
                }
            });
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            return null;
        }
    }

    /** Returns {@code true} only when {@code root} holds a bindable karaoke badge and label. */
    public static boolean hasBindableBadgeViews(View root, String hostPackage) {
        if (root == null || hostPackage == null) return false;
        try {
            Resources res = root.getResources();
            int badgeId = res.getIdentifier("karaoke_badge", "id", hostPackage);
            int textId = res.getIdentifier("karaoke_badge_text", "id", hostPackage);
            if (badgeId == 0 || textId == 0) return false;
            View badge = root.findViewById(badgeId);
            if (badge == null || !(badge.getParent() instanceof ViewGroup)) return false;
            return badge.findViewById(textId) instanceof TextView;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Method resolveBadgeUpdater(Class<?> fragment, Class<?> stateEnum) {
        Method c2 = null;
        Method unique = null;
        int count = 0;
        for (Method m : fragment.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            if (m.getReturnType() != void.class) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length != 1 || params[0] != stateEnum) continue;
            if ("C2".equals(m.getName())) {
                c2 = m;
                break;
            }
            unique = m;
            count++;
        }
        Method chosen = c2 != null ? c2 : (count == 1 ? unique : null);
        if (chosen != null) chosen.setAccessible(true);
        return chosen;
    }

    /** Hides any already-running host karaoke_badge animation cleanly when takeover activates. */
    public static void clearHostKaraokeBadge(View root, String hostPackage) {
        if (root == null || hostPackage == null) return;
        try {
            int id = root.getResources().getIdentifier("karaoke_badge", "id", hostPackage);
            if (id == 0) return;
            View badge = root.findViewById(id);
            if (badge == null) return;
            if (badge.animate() != null) badge.animate().cancel();
            badge.setAlpha(0f);
            if (badge.getVisibility() == View.VISIBLE) {
                badge.setVisibility(View.INVISIBLE);
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Resolves the host's own {@code @color/audio_badge_color} ({@code #73FFFFFF} in Apple Music
     * 1635) so steady Sing matches the native quality badge brightness, mirroring iOS's shared
     * {@code UIColor.tertiaryLabelColor}.
     */
    public static int resolveBaseColor(View view, String hostPackage) {
        if (view == null || hostPackage == null) return FALLBACK_BASE_COLOR;
        try {
            Resources res = view.getResources();
            int id = res.getIdentifier("audio_badge_color", "color", hostPackage);
            if (id != 0) {
                int color = res.getColor(id, view.getContext() != null ? view.getContext().getTheme() : null);
                if ((color >>> 24) > 0) return color;
            }
        } catch (RuntimeException | LinkageError ignored) {}
        return FALLBACK_BASE_COLOR;
    }

    /**
     * Returns {@code true} when a sibling quality badge ({@code audio_badge_with_text} or
     * {@code audio_badge_no_text}) in the same seek-bar container is currently visible with
     * positive alpha (e.g. still running its 250 ms shrink-fade yield).
     */
    public static boolean isSiblingQualityBadgeVisible(View karaokeBadge, String hostPackage) {
        if (karaokeBadge == null || hostPackage == null) return false;
        ViewParent parent = karaokeBadge.getParent();
        if (!(parent instanceof ViewGroup group)) return false;
        try {
            Resources res = karaokeBadge.getResources();
            int withTextId = res.getIdentifier("audio_badge_with_text", "id", hostPackage);
            if (isVisiblyShown(withTextId != 0 ? group.findViewById(withTextId) : null, karaokeBadge)) {
                return true;
            }
            int noTextId = res.getIdentifier("audio_badge_no_text", "id", hostPackage);
            return isVisiblyShown(noTextId != 0 ? group.findViewById(noTextId) : null, karaokeBadge);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isVisiblyShown(View candidate, View self) {
        return candidate != null
                && candidate != self
                && candidate.getVisibility() == View.VISIBLE
                && candidate.getAlpha() > 0.01f;
    }
}
