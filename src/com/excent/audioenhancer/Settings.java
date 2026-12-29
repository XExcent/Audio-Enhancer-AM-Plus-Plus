package com.excent.audioenhancer;

import java.io.*;
import java.util.*;

public final class Settings {
    public enum Feature {
        QUALITY(null), USB(null), MENU(null), TOAST(null), SING(null), KEEP_LYRICS_CONTROLS(null),
        USB_EXCLUSIVE(USB), BIT_PERFECT(USB), EXTENDED_BADGE(MENU), QUICK_MENU(MENU), FAST_MENU(MENU),
        LIQUID_GLASS_MENU(MENU);

        final Feature parent;
        Feature(Feature parent) { this.parent = parent; }
    }
    enum Scene {
        CELLULAR("蜂窝网络流播放"), WIFI("Wi-Fi 流播放"), DOWNLOAD("下载");
        final String label;
        Scene(String label) { this.label = label; }
    }
    public static final List<Mode> TIERS = Collections.unmodifiableList(
            Arrays.asList(Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT, Mode.ATMOS));

    public static final class Route {
        final List<Mode> order;
        final int enabledCount;
        Route(List<Mode> order, int enabledCount) {
            if (order.size() != TIERS.size() || !new HashSet<>(order).equals(new HashSet<>(TIERS))
                    || enabledCount < 0 || enabledCount > order.size()) throw new IllegalArgumentException("Invalid route");
            this.order = Collections.unmodifiableList(new ArrayList<>(order));
            this.enabledCount = enabledCount;
        }
        public List<Mode> active() { return order.subList(0, enabledCount); }
        List<Mode> active(boolean includeAtmos) {
            if (includeAtmos) return active();
            List<Mode> visible = new ArrayList<>(enabledCount);
            for (int i = 0; i < enabledCount; i++) {
                Mode m = order.get(i);
                if (m != Mode.ATMOS) visible.add(m);
            }
            return Collections.unmodifiableList(visible);
        }
        List<Mode> visibleOrder(boolean includeAtmos) {
            if (includeAtmos) return order;
            List<Mode> visible = new ArrayList<>(order.size());
            for (Mode m : order) {
                if (m != Mode.ATMOS) visible.add(m);
            }
            return Collections.unmodifiableList(visible);
        }
        boolean hasOnlyAtmosEnabled() {
            return enabledCount == 1 && order.get(0) == Mode.ATMOS;
        }
        Route toggle(Mode mode, boolean enabled) {
            int index = order.indexOf(mode);
            if ((index < enabledCount) == enabled) return this;
            List<Mode> changed = new ArrayList<>(order);
            changed.remove(mode);
            int count = enabledCount + (enabled ? 1 : -1);
            changed.add(enabled ? enabledCount : changed.size(), mode);
            return new Route(changed, count);
        }
        Route move(int from, int to) {
            if (from < 0 || to < 0 || from >= enabledCount || to >= enabledCount) return this;
            List<Mode> changed = new ArrayList<>(order);
            changed.add(to, changed.remove(from));
            return new Route(changed, enabledCount);
        }
        /**
         * Moves an active tier within the visible subset while preserving hidden {@link Mode#ATMOS}
         * enabled state and relative slot unchanged.
         */
        Route moveActiveTier(Mode tier, int targetVisibleIndex, boolean includeAtmos) {
            if (includeAtmos) {
                return move(order.indexOf(tier), targetVisibleIndex);
            }
            if (tier == null || tier == Mode.ATMOS) return this;
            List<Mode> visibleActive = active(false);
            int fromVisible = visibleActive.indexOf(tier);
            if (fromVisible < 0 || targetVisibleIndex < 0
                    || targetVisibleIndex >= visibleActive.size()
                    || fromVisible == targetVisibleIndex) {
                return this;
            }
            List<Mode> reordered = new ArrayList<>(visibleActive);
            reordered.add(targetVisibleIndex, reordered.remove(fromVisible));
            List<Mode> changed = new ArrayList<>(order);
            int vi = 0;
            for (int i = 0; i < enabledCount; i++) {
                if (changed.get(i) != Mode.ATMOS) {
                    changed.set(i, reordered.get(vi++));
                }
            }
            return new Route(changed, enabledCount);
        }
        String encode() {
            StringJoiner join = new StringJoiner(",");
            for (Mode mode : order) join.add(mode.name());
            return enabledCount + ":" + join;
        }
        static Route decode(String value) {
            String[] parts = value.split(":", -1);
            if (parts.length != 2) throw new IllegalArgumentException("Invalid route");
            List<Mode> modes = new ArrayList<>();
            for (String name : parts[1].split(",")) modes.add(Mode.valueOf(name));
            return new Route(modes, Integer.parseInt(parts[0]));
        }
        Mode requestStereo() {
            // Request a ceiling that includes all enabled stereo candidates.
            if (active().contains(Mode.HI_RES)) return Mode.HI_RES;
            if (active().contains(Mode.LOSSLESS)) return Mode.LOSSLESS;
            if (active().contains(Mode.HIGH)) return Mode.HIGH;
            return Mode.EFFICIENT;
        }
    }

    private final EnumMap<Scene, Route> routes;
    private final EnumSet<Feature> switches;
    final boolean cellularSame, downloadSame;
    private Settings(Map<Scene, Route> routes, boolean cellularSame, boolean downloadSame,
                     EnumSet<Feature> switches) {
        this.switches = switches.clone();
        this.routes = new EnumMap<>(Scene.class);
        this.routes.putAll(routes);
        for (Scene scene : Scene.values()) Objects.requireNonNull(this.routes.get(scene));
        this.cellularSame = cellularSame;
        this.downloadSame = downloadSame;
    }
    public boolean checked(Feature feature) { return switches.contains(feature); }
    public boolean enabled(Feature feature) {
        return checked(feature) && (feature.parent == null || enabled(feature.parent));
    }
    Settings withSwitch(Feature feature, boolean checked) {
        EnumSet<Feature> changed = switches.clone();
        if (checked) changed.add(feature);
        else changed.remove(feature);
        return new Settings(routes, cellularSame, downloadSame, changed);
    }
    Settings withRoutesFrom(Settings draft) {
        return new Settings(draft.routes, draft.cellularSame, draft.downloadSame, switches);
    }
    boolean same(Scene scene) {
        return scene == Scene.CELLULAR && cellularSame || scene == Scene.DOWNLOAD && downloadSame;
    }
    Route stored(Scene scene) { return routes.get(scene); }
    Route effective(Scene scene) { return routes.get(same(scene) ? Scene.WIFI : scene); }
    Settings withRoute(Scene scene, Route route) {
        EnumMap<Scene, Route> changed = new EnumMap<>(routes);
        changed.put(scene, route);
        return new Settings(changed, cellularSame, downloadSame, switches);
    }
    Settings withSame(Scene scene, boolean same) {
        return new Settings(routes, scene == Scene.CELLULAR ? same : cellularSame,
                scene == Scene.DOWNLOAD ? same : downloadSame, switches);
    }
    static Settings defaults() {
        EnumMap<Scene, Route> routes = new EnumMap<>(Scene.class);
        for (Scene scene : Scene.values()) routes.put(scene, new Route(TIERS, 0));
        return new Settings(routes, false, false, EnumSet.noneOf(Feature.class));
    }
    byte[] encode() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("version", "2");
        for (Feature feature : Feature.values()) properties.setProperty(feature.name(), Boolean.toString(checked(feature)));
        for (Scene scene : Scene.values()) properties.setProperty(scene.name(), stored(scene).encode());
        properties.setProperty("cellularSame", Boolean.toString(cellularSame));
        properties.setProperty("downloadSame", Boolean.toString(downloadSame));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        properties.store(output, null);
        return output.toByteArray();
    }
    static Settings decode(byte[] bytes) throws IOException {
        Properties properties = new Properties();
        properties.load(new ByteArrayInputStream(bytes));
        if (!"2".equals(properties.getProperty("version"))) throw new IOException("Unsupported settings version");
        EnumMap<Scene, Route> routes = new EnumMap<>(Scene.class);
        try {
            for (Scene scene : Scene.values()) routes.put(scene, Route.decode(properties.getProperty(scene.name(), "")));
        } catch (IllegalArgumentException badRoute) {
            throw new IOException("Invalid audio quality route", badRoute);
        }
        EnumSet<Feature> switches = EnumSet.noneOf(Feature.class);
        for (Feature feature : Feature.values()) {
            if (Boolean.parseBoolean(properties.getProperty(feature.name()))) switches.add(feature);
        }
        return new Settings(routes, Boolean.parseBoolean(properties.getProperty("cellularSame")),
                Boolean.parseBoolean(properties.getProperty("downloadSame")), switches);
    }
}
