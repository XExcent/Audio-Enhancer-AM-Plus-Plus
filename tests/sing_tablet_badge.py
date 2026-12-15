"""Run the production Sing badge before-hook on mock view trees, with the actual AM++ SDK API."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


SOURCES = {
    "android/content/res/Resources.java": """
package android.content.res;
public class Resources {
    public int badgeID = 2;
    public int getIdentifier(String name, String type, String pkg) {
        return switch (name) { case "controls" -> 1; case "karaoke_badge" -> badgeID; default -> 0; };
    }
}
""",
    "android/app/Application.java": """
package android.app;
import android.content.res.Resources;
public class Application {
    public final Resources resources = new Resources();
    public Resources getResources() { return resources; }
}
""",
    "android/os/Looper.java": """
package android.os;
public class Looper {
    private static final Looper MAIN = new Looper();
    public static boolean mainThread = true;
    public static Looper getMainLooper() { return MAIN; }
    public static Looper myLooper() { return mainThread ? MAIN : null; }
}
""",
    "android/view/ViewParent.java": "package android.view; public interface ViewParent {}",
    "android/view/View.java": """
package android.view;
public class View {
    public static final int VISIBLE = 0, INVISIBLE = 4, GONE = 8;
    public int id, visibility;
    public ViewParent parent;
    public final int getId() { return id; }
    public int getVisibility() { return visibility; }
    public ViewParent getParent() { return parent; }
    @SuppressWarnings("unchecked")
    public <T extends View> T findViewById(int id) { return this.id == id ? (T) this : null; }
}
""",
    "android/view/ViewGroup.java": """
package android.view;
public class ViewGroup extends View implements ViewParent {
    public final java.util.List<View> children = new java.util.ArrayList<>();
    public void add(View view) { children.add(view); view.parent = this; }
    @Override public <T extends View> T findViewById(int id) {
        T own = super.findViewById(id);
        if (own != null) return own;
        for (View child : children) {
            T found = child.findViewById(id);
            if (found != null) return found;
        }
        return null;
    }
}
""",
    "com/apple/android/music/common/views/VocalAttenuationControl.java": """
package com.apple.android.music.common.views;
public class VocalAttenuationControl { public enum d { OFF, ON, DRAGGING } }
""",
    "com/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout.java": """
package com.apple.android.music.common.views;
public class FullWidthAlphaGradientFlexboxLayout extends android.view.ViewGroup {}
""",
    "com/apple/android/music/player/fragment/PlayerLyricsViewFragment.java": """
package com.apple.android.music.player.fragment;
import android.view.View;
import com.apple.android.music.common.views.VocalAttenuationControl;
public final class PlayerLyricsViewFragment {
    public int id, animations;
    public View root;
    public int getId() { return id; }
    public View getView() { return root; }
    public void C2(VocalAttenuationControl.d state) { animations++; }
}
""",
    "com/excent/audioenhancer/SingTabletBadgeChecks.java": """
package com.excent.audioenhancer;

import android.app.Application;
import android.os.Looper;
import android.view.*;
import com.apple.android.music.common.views.FullWidthAlphaGradientFlexboxLayout;
import com.apple.android.music.common.views.VocalAttenuationControl.d;
import com.apple.android.music.player.fragment.PlayerLyricsViewFragment;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.*;

public final class SingTabletBadgeChecks {
    private static final int RIGHT = 0x00a71606;
    private static int checks;
    private static void check(boolean actual, String why) {
        if (!actual) throw new AssertionError(why);
        checks++;
    }

    private static final class Fixture implements AutoCloseable {
        final HookGroup group = new HookGroup();
        final Application app = new Application();
        final ViewGroup right = new ViewGroup();
        final ViewGroup root = new ViewGroup();
        final ViewGroup controls = new ViewGroup();
        final View badge = new FullWidthAlphaGradientFlexboxLayout();
        final PlayerLyricsViewFragment fragment = new PlayerLyricsViewFragment();
        int logs;
        PluginHook callback;
        Method target;

        Fixture() {
            right.id = fragment.id = RIGHT;
            controls.id = 1;
            controls.visibility = View.GONE;
            badge.id = 2;
            fragment.root = root;
            right.add(root);
            root.add(controls);
            controls.add(badge);
        }

        void install(long build, String pkg) {
            var hooks = (PluginHooks) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PluginHooks.class}, (proxy, method, args) -> {
                        check(method.getName().equals("hook") && !((Boolean) args[1]), "nonexclusive before-hook");
                        target = (Method) args[0];
                        callback = (PluginHook) args[2];
                        return (PluginRegistration) () -> callback = null;
                    });
            var runtime = (PluginContext) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PluginContext.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getHostVersionCode" -> build;
                        case "getHostPackageName" -> pkg;
                        case "getHostClassLoader" -> getClass().getClassLoader();
                        case "getApplication" -> app;
                        case "getHooks" -> hooks;
                        case "log" -> { logs++; yield null; }
                        default -> throw new AssertionError("Unexpected call " + method);
                    });
            SingTabletBadgeGuard.install(runtime, group);
        }

        void expect(d mode, boolean skip, String label) throws Exception {
            int count = fragment.animations;
            PluginCall call = new PluginCall(target, fragment, new Object[]{mode}, null, null);
            callback.before(call);
            if (!call.isOutcomeChanged()) target.invoke(fragment, mode);
            check(call.getThrowable() == null && fragment.animations - count == (skip ? 0 : 1), label);
        }

        public void close() { group.close(); }
    }

    public static void main(String[] args) throws Exception {
        String pkg = "com.apple.android.music";
        try (Fixture f = new Fixture()) {
            for (long unsupported : new long[]{1629, 1634, 1636}) {
                f.install(unsupported, pkg);
                check(f.callback == null, "unverified host " + unsupported + " must not install guard");
            }
        }
        for (long build : new long[]{1631, 1635}) {
            checkSupportedBuild(build, pkg);
        }
        System.out.println(checks + " Sing tablet badge before-hook checks passed (1631 and 1635)");
    }

    private static void checkSupportedBuild(long build, String pkg) throws Exception {
        try (Fixture f = new Fixture()) {
            f.install(build, "com.other");
            check(f.callback == null, "wrong package does not install guard");
            f.app.resources.badgeID = 0;
            f.install(build, pkg);
            check(f.callback == null && f.logs == 1, "missing resource degrades safely");
            f.app.resources.badgeID = 2;
            f.install(build, pkg);
            check(f.target.getName().equals("C2") && f.target.getReturnType() == void.class
                    && f.target.getParameterTypes()[0] == d.class, "exact host target only");
            f.expect(d.ON, true, "right pane hidden badge enable");
            f.expect(d.OFF, true, "right pane hidden badge disable");
            f.expect(d.DRAGGING, false, "unknown state unchanged");
            f.expect(null, false, "null state unchanged");
            f.fragment.id = 7;
            f.expect(d.ON, false, "other fragment");
            f.fragment.id = RIGHT;
            f.right.id = 7;
            f.expect(d.ON, false, "other root parent");
            f.right.id = RIGHT;
            f.root.parent = null;
            f.expect(d.ON, false, "detached root");
            f.root.parent = f.right;
            f.controls.visibility = View.VISIBLE;
            f.expect(d.ON, false, "visible controls");
            f.controls.visibility = View.INVISIBLE;
            f.expect(d.OFF, false, "not GONE");
            f.controls.visibility = View.GONE;
            f.controls.children.clear();
            f.root.add(f.badge);
            f.expect(d.ON, false, "badge outside controls");
            View wrong = new View();
            wrong.id = 2;
            f.controls.add(wrong);
            f.expect(d.ON, false, "unexpected badge class");
            f.controls.children.clear();
            f.root.children.remove(f.badge);
            f.controls.add(f.badge);
            Looper.mainThread = false;
            f.expect(d.ON, false, "not main thread");
            Looper.mainThread = true;
            f.expect(d.OFF, true, "restored right pane");
            f.close();
            check(f.callback == null, "guard released with Sing");
        }
    }
}
""",
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jdk-bin", type=Path)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    jdk = args.jdk_bin or Path(shutil.which("javac")).parent
    suffix = ".exe" if os.name == "nt" else ""
    sdk = repo / "lib/ampp-plugin-api-v2.jar"
    with tempfile.TemporaryDirectory(prefix="sing-tablet-jvm-") as directory:
        out = Path(directory)
        for name, source in SOURCES.items():
            target = out / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(source, encoding="utf8")
        production = repo / "src/com/excent/audioenhancer"
        subprocess.run([
            str(jdk / f"javac{suffix}"), "--release", "21", "-encoding", "UTF-8", "-cp", str(sdk),
            "-d", str(out), *map(str, out.rglob("*.java")), str(production / "HookGroup.java"),
            str(production / "SingTabletBadgeGuard.java"),
        ], check=True)
        subprocess.run([
            str(jdk / f"java{suffix}"), "-cp", os.pathsep.join(map(str, (out, sdk))),
            "com.excent.audioenhancer.SingTabletBadgeChecks",
        ], check=True)


if __name__ == "__main__":
    main()
