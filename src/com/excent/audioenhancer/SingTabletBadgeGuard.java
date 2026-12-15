package com.excent.audioenhancer;

import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Suppress the host Sing badge animation only in AM++'s deliberately hidden tablet controls. */
final class SingTabletBadgeGuard {
    private static final String PACKAGE = "com.apple.android.music";
    private static final String LYRICS_FRAGMENT = PACKAGE + ".player.fragment.PlayerLyricsViewFragment";
    private static final String SING_STATE = PACKAGE + ".common.views.VocalAttenuationControl$d";
    private static final String KARAOKE_BADGE = PACKAGE + ".common.views.FullWidthAlphaGradientFlexboxLayout";
    // AM++ 1.7.4/1.7.5 FragmentDualPanePolicy.RIGHT_HOST_ID. Verify both fragment and actual parent.
    private static final int RIGHT_HOST_ID = 0x00a71606;
    private static final long VERIFIED_BETA_BUILD = 1631;
    private static final long VERIFIED_STABLE_BUILD = 1635;

    static void install(PluginContext runtime, HookGroup group) {
        long build = runtime.getHostVersionCode();
        if ((build != VERIFIED_BETA_BUILD && build != VERIFIED_STABLE_BUILD)
                || !PACKAGE.equals(runtime.getHostPackageName())) return;
        try {
            var loader = runtime.getHostClassLoader();
            var fragment = Class.forName(LYRICS_FRAGMENT, false, loader);
            var state = Class.forName(SING_STATE, false, loader);
            var badgeClass = Class.forName(KARAOKE_BADGE, false, loader);
            // In both verified Apple Music builds this is the standalone badge animation, not the Sing toggle.
            Method update = fragment.getDeclaredMethod("C2", state);
            Method getId = fragment.getMethod("getId");
            Method getView = fragment.getMethod("getView");
            if (!state.isEnum() || !ViewGroup.class.isAssignableFrom(badgeClass)
                    || update.getReturnType() != void.class || Modifier.isStatic(update.getModifiers())
                    || getId.getReturnType() != int.class || !View.class.isAssignableFrom(getView.getReturnType())) {
                runtime.log("Sing 平板徽标保护：宿主签名不符，未安装", null);
                return;
            }
            var resources = runtime.getApplication().getResources();
            int controlsId = resources.getIdentifier("controls", "id", PACKAGE);
            int badgeId = resources.getIdentifier("karaoke_badge", "id", PACKAGE);
            if (controlsId == 0 || badgeId == 0) {
                runtime.log("Sing 平板徽标保护：宿主资源缺失，未安装", null);
                return;
            }
            group.add(runtime.getHooks().hook(update, false, new PluginHook() {
                @Override public void before(PluginCall call) throws Exception {
                    if (Looper.myLooper() != Looper.getMainLooper() || !fragment.isInstance(call.getReceiver())) return;
                    Object value = call.getArguments()[0];
                    if (!state.isInstance(value)) return;
                    String mode = ((Enum<?>) value).name();
                    if (!"ON".equals(mode) && !"OFF".equals(mode)) return;
                    if (((Integer) getId.invoke(call.getReceiver())) != RIGHT_HOST_ID) return;
                    if (!(getView.invoke(call.getReceiver()) instanceof View root)) return;
                    if (!(root.getParent() instanceof ViewGroup parent) || parent.getId() != RIGHT_HOST_ID) return;
                    View controls = root.findViewById(controlsId);
                    if (!(controls instanceof ViewGroup) || controls.getVisibility() != View.GONE) return;
                    if (!badgeClass.isInstance(controls.findViewById(badgeId))) return;

                    // Controls are GONE before their first layout, so the gradient mask may not
                    // exist. In this pane the badge isn't displayed anyway. The surrounding click
                    // still notifies the playback controller, closes the tip, and logs metrics.
                    call.returnResult(null);
                }
            }));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            // A missing optional host binding must not prevent the rest of Sing from loading.
            runtime.log("Sing 平板徽标保护不可用", error);
        }
    }

    private SingTabletBadgeGuard() {}
}
