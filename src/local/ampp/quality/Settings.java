package local.ampp.quality;

import java.io.*;
import java.util.*;

final class Settings {
    enum Scene {
        CELLULAR("蜂窝网络流播放"), WIFI("Wi-Fi 流播放"), DOWNLOAD("下载");
        final String label;
        Scene(String label) { this.label = label; }
    }
    static final List<Mode> TIERS = Collections.unmodifiableList(
            Arrays.asList(Mode.HI_RES, Mode.LOSSLESS, Mode.HIGH, Mode.EFFICIENT, Mode.ATMOS));

    static final class Route {
        final List<Mode> order;
        final int enabledCount;
        Route(List<Mode> order, int enabledCount) {
            if (order.size() != TIERS.size() || !new HashSet<>(order).equals(new HashSet<>(TIERS))
                    || enabledCount < 0 || enabledCount > order.size()) throw new IllegalArgumentException("Invalid route");
            this.order = Collections.unmodifiableList(new ArrayList<>(order));
            this.enabledCount = enabledCount;
        }
        List<Mode> active() { return order.subList(0, enabledCount); }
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
    final boolean cellularSame, downloadSame, usbEnabled;
    Settings(Map<Scene, Route> routes, boolean cellularSame, boolean downloadSame) {
        this(routes, cellularSame, downloadSame, false);
    }
    Settings(Map<Scene, Route> routes, boolean cellularSame, boolean downloadSame, boolean usbEnabled) {
        this.usbEnabled = usbEnabled;
        this.routes = new EnumMap<>(Scene.class);
        this.routes.putAll(routes);
        for (Scene scene : Scene.values()) Objects.requireNonNull(this.routes.get(scene));
        this.cellularSame = cellularSame;
        this.downloadSame = downloadSame;
    }
    boolean same(Scene scene) {
        return scene == Scene.CELLULAR && cellularSame || scene == Scene.DOWNLOAD && downloadSame;
    }
    Route stored(Scene scene) { return routes.get(scene); }
    Route effective(Scene scene) { return routes.get(same(scene) ? Scene.WIFI : scene); }
    Settings withRoute(Scene scene, Route route) {
        EnumMap<Scene, Route> changed = new EnumMap<>(routes);
        changed.put(scene, route);
        return new Settings(changed, cellularSame, downloadSame, usbEnabled);
    }
    Settings withSame(Scene scene, boolean same) {
        return new Settings(routes, scene == Scene.CELLULAR ? same : cellularSame,
                scene == Scene.DOWNLOAD ? same : downloadSame, usbEnabled);
    }
    Settings withUsb(boolean enabled) {
        return new Settings(routes, cellularSame, downloadSame, enabled);
    }
    static Settings migrated(Mode old) {
        List<Mode> order = new ArrayList<>();
        if (old != Mode.ORIGINAL) {
            order.add(old.primary());
            if (old.fallback != null) order.add(old.fallback);
        }
        int enabled = old == Mode.ORIGINAL ? TIERS.size() : order.size();
        for (Mode tier : TIERS) if (!order.contains(tier)) order.add(tier);
        Route streaming = new Route(order, enabled);
        EnumMap<Scene, Route> routes = new EnumMap<>(Scene.class);
        routes.put(Scene.WIFI, streaming);
        routes.put(Scene.CELLULAR, streaming);
        routes.put(Scene.DOWNLOAD, new Route(TIERS, TIERS.size()));
        return new Settings(routes, false, false);
    }
    byte[] encode() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("version", "1");
        properties.setProperty("usbEnabled", Boolean.toString(usbEnabled));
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
        if (!"1".equals(properties.getProperty("version"))) throw new IOException("Unsupported settings version");
        EnumMap<Scene, Route> routes = new EnumMap<>(Scene.class);
        for (Scene scene : Scene.values()) routes.put(scene, Route.decode(properties.getProperty(scene.name(), "")));
        return new Settings(routes, Boolean.parseBoolean(properties.getProperty("cellularSame")),
                Boolean.parseBoolean(properties.getProperty("downloadSame")),
                Boolean.parseBoolean(properties.getProperty("usbEnabled", "false")));
    }
}
