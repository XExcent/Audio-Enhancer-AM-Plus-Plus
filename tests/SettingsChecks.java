package com.excent.audioenhancer;

import java.io.IOException;
import java.util.List;

/** Runnable on a JDK, with no Android or host dependencies. */
public final class SettingsChecks {
    private static int count;
    static void check(boolean passed, String name) {
        if (!passed) throw new AssertionError(name);
        count++;
    }

    public static void main(String[] args) throws IOException {
        Settings defaults = Settings.defaults();
        for (Settings.Feature feature : Settings.Feature.values()) {
            check(!defaults.checked(feature), "default " + feature);
            Settings only = defaults.withSwitch(feature, true);
            check(only.enabled(feature) == (feature.parent == null), "independent switch " + feature);
        }
        for (Settings.Scene scene : Settings.Scene.values()) {
            check(defaults.stored(scene).active().isEmpty(), "default tiers " + scene);
            check(!defaults.same(scene), "default inheritance " + scene);
        }

        Settings saved = defaults.withSwitch(Settings.Feature.QUALITY, true);
        Settings draft = saved.withRoute(Settings.Scene.WIFI, saved.stored(Settings.Scene.WIFI)
                .toggle(Mode.LOSSLESS, true).toggle(Mode.ATMOS, true).move(1, 0))
                .withSame(Settings.Scene.CELLULAR, true);
        Settings switched = saved.withSwitch(Settings.Feature.USB, true)
                .withSwitch(Settings.Feature.BIT_PERFECT, true);
        check(switched.stored(Settings.Scene.WIFI).active().isEmpty(), "USB edit did not commit quality draft");
        check(switched.withSwitch(Settings.Feature.QUALITY, false).effective(Settings.Scene.CELLULAR)
                .active().isEmpty(), "disabling quality did not commit draft");
        Settings applied = switched.withRoutesFrom(draft);
        check(applied.enabled(Settings.Feature.BIT_PERFECT), "route edit retained USB changes");
        check(applied.effective(Settings.Scene.CELLULAR).active().equals(List.of(Mode.ATMOS, Mode.LOSSLESS)),
                "effective route uses Wi-Fi order");
        check(applied.stored(Settings.Scene.CELLULAR).active().isEmpty(), "inherited route preserved local tiers");
        for (boolean quick : new boolean[]{false, true}) {
            for (boolean fast : new boolean[]{false, true}) {
                Settings menu = applied.withSwitch(Settings.Feature.MENU, true)
                        .withSwitch(Settings.Feature.QUICK_MENU, quick).withSwitch(Settings.Feature.FAST_MENU, fast)
                        .withSwitch(Settings.Feature.QUICK_ANIMATION, true).withSwitch(Settings.Feature.FAST_ANIMATION, true);
                check(menu.enabled(Settings.Feature.QUICK_ANIMATION) == quick, "quick animation parent");
                check(menu.enabled(Settings.Feature.FAST_ANIMATION) == fast, "fast animation parent");
                Settings off = menu.withSwitch(Settings.Feature.MENU, false);
                check(!off.enabled(Settings.Feature.QUICK_MENU) && !off.enabled(Settings.Feature.FAST_MENU),
                        "menu master disables features");
                Settings reloaded = Settings.decode(off.encode()).withSwitch(Settings.Feature.MENU, true);
                check(reloaded.enabled(Settings.Feature.QUICK_MENU) == quick && reloaded.enabled(Settings.Feature.FAST_MENU) == fast,
                        "menu settings restored independently");
                check(reloaded.checked(Settings.Feature.QUICK_ANIMATION) && reloaded.checked(Settings.Feature.FAST_ANIMATION),
                        "saved child values survive master off");
            }
        }

        Settings glassOn = defaults.withSwitch(Settings.Feature.MENU, true)
                .withSwitch(Settings.Feature.LIQUID_GLASS_MENU, true);
        check(glassOn.enabled(Settings.Feature.LIQUID_GLASS_MENU), "liquid glass menu enabled under MENU");
        check(!glassOn.withSwitch(Settings.Feature.MENU, false).enabled(Settings.Feature.LIQUID_GLASS_MENU),
                "liquid glass menu gated by MENU");
        Settings glassReloaded = Settings.decode(glassOn.encode());
        check(glassReloaded.enabled(Settings.Feature.LIQUID_GLASS_MENU), "liquid glass menu survives encode/decode");
        String legacyV2 = new String(glassOn.encode(), java.nio.charset.StandardCharsets.ISO_8859_1)
                .replaceFirst("LIQUID_GLASS_MENU=true\\r?\\n?", "");
        Settings legacyDecoded = Settings.decode(legacyV2.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        check(!legacyDecoded.checked(Settings.Feature.LIQUID_GLASS_MENU),
                "legacy v2 properties without LIQUID_GLASS_MENU default to false");

        // Verify all three runtime-effect save toasts and feature timing classification.
        check("已保存并启用设置".equals(QualityPlugin.SAVED_ON), "SAVED_ON wording");
        check("已保存并停用设置".equals(QualityPlugin.SAVED_OFF), "SAVED_OFF wording");
        check("已保存设置，重启 Apple Music 后启用或停用".equals(QualityPlugin.SAVED_RESTART), "SAVED_RESTART wording");
        check(QualityPlugin.SAVED_RESTART.equals(QualityPlugin.saveToast(QualityPlugin.EffectTiming.RESTART_REQUIRED, true)),
                "restart toast ON");
        check(QualityPlugin.SAVED_RESTART.equals(QualityPlugin.saveToast(QualityPlugin.EffectTiming.RESTART_REQUIRED, false)),
                "restart toast OFF");
        for (Settings.Feature feature : Settings.Feature.values()) {
            check(QualityPlugin.effectTiming(feature) == QualityPlugin.EffectTiming.IMMEDIATE,
                    "effectTiming IMMEDIATE for " + feature);
            check(QualityPlugin.SAVED_ON.equals(QualityPlugin.saveToast(feature, true)),
                    "saveToast ON for " + feature);
            check(QualityPlugin.SAVED_OFF.equals(QualityPlugin.saveToast(feature, false)),
                    "saveToast OFF for " + feature);
        }
        System.out.println(count + " configuration checks passed");
    }
}
