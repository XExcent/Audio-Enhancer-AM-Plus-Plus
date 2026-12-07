"""
Build the plugin in a temporary directory and run its JVM and optional host-contract checks.
"""
from pathlib import Path
import argparse, json, os, shutil, struct, subprocess, sys, tempfile, zipfile


def verify_apk_contract(apk_path: Path, aapt2_path: Path):
    print("==> Verifying Apple Music 1626 APK contract...")
    required_resources = [
        "id/audio_badge_icon",
        "id/audio_badge_no_text",
        "id/audio_badge_text",
        "id/audio_badge_with_text",
        "id/settings_audio_quality",
        "drawable/ic_nowplaying_lossless",
        "drawable/ic_nowplaying_dolby_atmos",
        "drawable/ic_disclosure_lossless",
        "drawable/ic_disclosure_dolby",
        "drawable/bg_lossless_audio_badge",
        "color/background_color_layer1",
        "color/apple_material_background",
        "color/apple_material_stroke",
        "color/label_color",
        "color/secondary_label_color",
        "color/separator_color",
        "color/translucent_separator_color",
        "color/track_highlight_color",
        "color/selector_audio_badge",
        "dimen/corner_radius_xl",
        "dimen/lossless_badge_horiz_margin",
        "dimen/lossless_badge_vert_margin",
        "string/player_lossless_indicator",
        "string/player_hi_res_lossless_indicator",
        "string/settings",
        "string/OK",
        "string/lossless_source_message",
        "string/quality_disclosure_audio_encoding_integer_pattern",
        "string/quality_disclosure_audio_encoding_pattern",
        "string/ax_dolby_atmos",
        "string/settings_streaming_option_high_quality_title",
        "string/settings_streaming_option_high_efficiency_title",
        "string/settings_dolby_atmos_preference_title",
        "string/setting_dolby_atmos_download_title",
        "string/settings_audio_quality_preference_title",
        "layout/player_progress_seek_bar",
        "layout/dialog_quality_disclosure",
    ]
    res_dump = subprocess.check_output([str(aapt2_path), "dump", "resources", str(apk_path)], text=True, encoding="utf8", errors="replace")
    missing_res = [r for r in required_resources if f" {r}\n" not in res_dump and f" {r}\r\n" not in res_dump]
    if missing_res:
        raise AssertionError(f"Missing 1626 APK resources: {missing_res}")

    # Verify DEX class & member contracts directly in apple-music-1626-base.apk
    def read_uleb128(d, o):
        res, shift = 0, 0
        while True:
            b = d[o]; o += 1
            res |= (b & 0x7f) << shift
            if not (b & 0x80):
                return res, o
            shift += 7

    found_classes = set()
    found_methods = set()
    found_fields = set()
    with zipfile.ZipFile(apk_path) as z:
        for name in z.namelist():
            if not name.endswith(".dex"):
                continue
            d = z.read(name)
            s_cnt, s_off, t_cnt, t_off, p_cnt, p_off, f_cnt, f_off, m_cnt, m_off, c_cnt, c_off = struct.unpack_from("<IIIIIIIIIIII", d, 56)
            str_cache = {}
            def get_str(i):
                s = str_cache.get(i)
                if s is None:
                    off = struct.unpack_from("<I", d, s_off + i * 4)[0]
                    _, pos = read_uleb128(d, off)
                    end = d.index(0, pos)
                    s = d[pos:end].decode("utf-8", "replace")
                    str_cache[i] = s
                return s
            def get_type(i):
                return get_str(struct.unpack_from("<I", d, t_off + i * 4)[0])
            target_classes = {
                "Lq8/qb;", "Lq8/pb;", "Lcom/apple/android/music/player/Y0;",
                "Lcom/apple/android/music/player/e1;", "Lcom/apple/android/music/common/R0;",
                "Lcom/apple/android/music/common/r;", "LM9/p;",
                "Lcom/apple/android/music/settings2/model/SettingsViewModel;",
                "Lcom/apple/android/music/settings2/model/AudioQualitySettingsViewModel;",
                "Lcom/apple/android/music/settings2/model/b$a;",
                "Lcom/apple/android/music/settings2/model/b$b$b;",
                "Lcom/apple/android/music/settings2/model/b$b$e;",
                "Lcom/apple/android/music/playback/player/datasource/PlayerHlsDataSourceFactory;",
                "Lcom/apple/android/music/playback/util/HlsDownloadInfo;",
                "Lcom/apple/android/music/playback/player/PlayerTrackSelector;",
                "Lcom/apple/android/music/playback/player/BaseMediaPlayerContext;",
                "Lcom/apple/android/music/playback/player/ExoMediaPlayer;",
            }
            for i in range(c_cnt):
                ci = struct.unpack_from("<I", d, c_off + i * 32)[0]
                cn = get_type(ci)
                if cn in target_classes:
                    found_classes.add(cn)
            for i in range(m_cnt):
                ci, pi, ni = struct.unpack_from("<HHI", d, m_off + i * 8)
                cn = get_type(ci)
                if cn in target_classes:
                    found_methods.add((cn, get_str(ni)))
            for i in range(f_cnt):
                ci, ti, ni = struct.unpack_from("<HHI", d, f_off + i * 8)
                cn = get_type(ci)
                if cn in target_classes:
                    found_fields.add((cn, get_str(ni)))

    expected_classes = {
        "Lq8/qb;", "Lq8/pb;", "Lcom/apple/android/music/player/Y0;",
        "Lcom/apple/android/music/player/e1;", "LM9/p;",
        "Lcom/apple/android/music/settings2/model/SettingsViewModel;",
        "Lcom/apple/android/music/settings2/model/AudioQualitySettingsViewModel;",
        "Lcom/apple/android/music/settings2/model/b$a;",
        "Lcom/apple/android/music/settings2/model/b$b$b;",
        "Lcom/apple/android/music/settings2/model/b$b$e;",
        "Lcom/apple/android/music/playback/player/datasource/PlayerHlsDataSourceFactory;",
        "Lcom/apple/android/music/playback/util/HlsDownloadInfo;",
        "Lcom/apple/android/music/playback/player/PlayerTrackSelector;",
        "Lcom/apple/android/music/playback/player/ExoMediaPlayer;",
    }
    expected_methods = {
        ("Lq8/qb;", "l"), ("LM9/p;", "a"),
        ("Lcom/apple/android/music/settings2/model/SettingsViewModel;", "getAudioCategory"),
        ("Lcom/apple/android/music/settings2/model/SettingsViewModel;", "getDownloadsCategory"),
        ("Lcom/apple/android/music/settings2/model/AudioQualitySettingsViewModel;", "getPreferenceItems"),
        ("Lcom/apple/android/music/playback/player/datasource/PlayerHlsDataSourceFactory;", "getDedicateDownloadedPlaylist"),
        ("Lcom/apple/android/music/playback/util/HlsDownloadInfo;", "isValid"),
        ("Lcom/apple/android/music/playback/player/PlayerTrackSelector;", "findRenderer"),
        ("Lcom/apple/android/music/playback/player/PlayerTrackSelector;", "shouldCrossFadeToNextItem"),
        ("Lcom/apple/android/music/playback/player/BaseMediaPlayerContext;", "canMakeNetworkRequestWithCurrentConditions"),
        ("Lcom/apple/android/music/playback/player/ExoMediaPlayer;", "onAudioInputFormatChanged"),
        ("Lcom/apple/android/music/playback/player/ExoMediaPlayer;", "onIsPlayingChanged"),
    }
    has_presenter_context_k = any(
        (owner, "K") in found_methods
        for owner in ("Lcom/apple/android/music/player/e1;", "Lcom/apple/android/music/common/r;", "Lcom/apple/android/music/common/R0;")
    )
    if not has_presenter_context_k:
        raise AssertionError("Missing inherited presenter Context getter K() on e1/r/R0")
    expected_fields = {
        ("Lq8/pb;", "X"), ("Lq8/pb;", "Y"), ("Lq8/pb;", "Z"), ("Lq8/pb;", "b0"),
        ("Lq8/pb;", "g0"), ("Lq8/pb;", "h0"), ("Lq8/qb;", "n0"),
        ("Lcom/apple/android/music/player/Y0;", "T"),
        ("Lcom/apple/android/music/player/Y0;", "U"),
        ("Lcom/apple/android/music/player/Y0;", "V"),
        ("Lcom/apple/android/music/player/Y0;", "W"),
        ("Lcom/apple/android/music/player/Y0;", "c"),
        ("Lcom/apple/android/music/player/Y0;", "a"),
        ("Lcom/apple/android/music/playback/player/ExoMediaPlayer;", "currentTrackFormat"),
        ("Lcom/apple/android/music/playback/player/datasource/PlayerHlsDataSourceFactory;", "hlsDownloadInfo"),
        ("Lcom/apple/android/music/playback/player/datasource/PlayerHlsDataSourceFactory;", "playerContext"),
        ("Lcom/apple/android/music/playback/player/PlayerTrackSelector;", "fadeControl"),
        ("Lcom/apple/android/music/settings2/model/b$a;", "a"),
        ("Lcom/apple/android/music/settings2/model/b$a;", "c"),
        ("Lcom/apple/android/music/settings2/model/b$a;", "d"),
        ("Lcom/apple/android/music/settings2/model/b$b$e;", "b"),
        ("Lcom/apple/android/music/settings2/model/b$b$e;", "c"),
        ("Lcom/apple/android/music/settings2/model/b$b$e;", "d"),
        ("Lcom/apple/android/music/settings2/model/b$b$e;", "e"),
        ("Lcom/apple/android/music/settings2/model/b$b$e;", "f"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "b"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "c"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "d"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "e"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "f"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "g"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "h"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "i"),
        ("Lcom/apple/android/music/settings2/model/b$b$b;", "j"),
    }
    if not expected_classes.issubset(found_classes):
        raise AssertionError(f"Missing 1626 classes: {expected_classes - found_classes}")
    if not expected_methods.issubset(found_methods):
        raise AssertionError(f"Missing 1626 methods: {expected_methods - found_methods}")
    if not expected_fields.issubset(found_fields):
        raise AssertionError(f"Missing 1626 fields: {expected_fields - found_fields}")
    print(f"    1626 APK contract verified: {len(required_resources)} resources, {len(expected_classes)} classes, {len(expected_methods)} methods, {len(expected_fields)} fields.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--gradle-cache", required=True, type=Path)
    parser.add_argument("--jdk-bin", type=Path, default=None)
    parser.add_argument("--apk", type=Path, default=None)
    parser.add_argument("--backdrop-host-jar", type=Path, default=None)
    args = parser.parse_args()

    repo = Path(__file__).resolve().parent.parent
    jdk_bin = args.jdk_bin or Path(shutil.which("javac")).parent
    java_exe = str(jdk_bin / ("java.exe" if os.name == "nt" else "java"))
    javac_exe = str(jdk_bin / ("javac.exe" if os.name == "nt" else "javac"))

    with tempfile.TemporaryDirectory(prefix="audioenhancer-menu-verify-") as tmp:
        out = Path(tmp)
        pinned = json.loads((repo / "build-dependencies.json").read_text(encoding="utf8"))
        groups = [
            "org.jetbrains.compose", "androidx.compose", "androidx.lifecycle", "androidx.savedstate",
            "androidx.annotation", "androidx.collection", "androidx.core", "androidx.activity",
            "androidx.navigationevent", "top.yukonga.miuix.kmp", "org.jetbrains.kotlinx",
            "org.jetbrains.kotlin", "org.jetbrains", "io.github.kyant0",
        ]
        refs = []
        for group in args.gradle_cache.iterdir():
            if not any(group.name == g or group.name.startswith(g + ".") for g in groups):
                continue
            for artifact in group.iterdir():
                if any(x in artifact.name for x in ["desktop", "compiler", "gradle", "plugin", "klib", "metadata", "tooling"]):
                    continue
                version = pinned.get(group.name + "/" + artifact.name)
                if version is None:
                    continue
                vdir = artifact / version
                if not vdir.exists():
                    continue
                for f in vdir.rglob("*"):
                    if f.name.endswith(("-sources.jar", "-javadoc.jar")):
                        continue
                    if f.suffix == ".jar":
                        refs.append(f)
                    elif f.suffix == ".aar":
                        with zipfile.ZipFile(f) as z:
                            if "classes.jar" in z.namelist():
                                target = out / (group.name + "-" + artifact.name + ".jar")
                                target.write_bytes(z.read("classes.jar"))
                                refs.append(target)

        android = args.sdk / "platforms/android-37.0/android.jar"
        sdkjar = repo / "lib/ampp-plugin-api-v1.jar"
        refs += [android, sdkjar]
        compiler = next((args.gradle_cache / "org.jetbrains.kotlin/kotlin-compiler-embeddable/2.4.10").rglob("*.jar"))
        compose = next((args.gradle_cache / "org.jetbrains.kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.10").rglob("*.jar"))
        classes = out / "classes"
        classes.mkdir()
        cp = os.pathsep.join(map(str, refs))

        def run_java(jargs, label):
            argfile = out / f"{label}.args"
            argfile.write_text("\n".join('"' + str(a).replace("\\", "/").replace('"', '\\"') + '"' for a in jargs), encoding="utf8")
            subprocess.run([java_exe, "@" + str(argfile)], check=True)

        print("==> Compiling full workspace (Kotlin 2.4.10 + Compose + Java 21) into isolated temp dir...")
        source_root = repo / "src/com/excent/audioenhancer"
        kt_files = sorted(source_root.rglob("*.kt"))
        java_files = sorted(source_root.rglob("*.java"))
        run_java(
            ["-Xmx2g", "-cp", os.pathsep.join([str(compiler), cp]),
             "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
             "-no-stdlib", "-no-reflect", "-jvm-target", "21",
             "-Xplugin=" + str(compose),
             "-classpath", cp, "-d", str(classes),
             *map(str, kt_files), *map(str, java_files)],
            "kotlinc",
        )
        javac_args = out / "javac.args"
        javac_args.write_text(
            "\n".join('"' + str(a).replace("\\", "/") + '"' for a in [
                "--release", "21", "-encoding", "UTF-8",
                "-cp", str(classes) + os.pathsep + cp,
                "-d", str(classes), *map(str, java_files)
            ]),
            encoding="utf8",
        )
        subprocess.run([javac_exe, "@" + str(javac_args)], check=True)

        plugin_jar = out / "plugin.jar"
        with zipfile.ZipFile(plugin_jar, "w") as z:
            for f in classes.rglob("*.class"):
                z.write(f, f.relative_to(classes).as_posix())

        print("==> Running D8 (min-api 26) into isolated temp dir...")
        run_java(
            ["-cp", str(args.sdk / "build-tools/37.0.0/lib/d8.jar"),
             "com.android.tools.r8.D8", "--release", "--min-api", "26",
             "--lib", str(android),
             *[v for f in refs if f != android for v in ("--classpath", str(f))],
             "--output", str(out / "code.jar"), str(plugin_jar)],
            "d8",
        )

        # Compile fake host stubs (q8.pb, q8.qb, Y0, e1) + MenuAndPlayerBadgeTest into test_classes
        print("==> Compiling & running MenuAndPlayerBadgeTest...")
        stubs_dir = out / "stubs"
        (stubs_dir / "q8").mkdir(parents=True)
        (stubs_dir / "com/apple/android/music/player").mkdir(parents=True)
        (stubs_dir / "com/apple/android/music/player/Y0.java").write_text(
            "package com.apple.android.music.player;\n"
            "public final class Y0 { public int T; public int U; public String V; public int W; public int c; public boolean a; }\n",
            encoding="utf8",
        )
        (stubs_dir / "com/apple/android/music/player/e1.java").write_text(
            "package com.apple.android.music.player;\nimport android.content.Context;\npublic final class e1 { public Context K() { return null; } }\n", encoding="utf8"
        )
        (stubs_dir / "q8/pb.java").write_text(
            "package q8;\nimport android.view.View;\nimport android.widget.*;\nimport com.apple.android.music.player.*;\n"
            "public abstract class pb { public ImageView X; public TextView Y; public LinearLayout Z; public View b0; public Y0 g0; public e1 h0; }\n",
            encoding="utf8",
        )
        (stubs_dir / "q8/qb.java").write_text(
            "package q8;\nimport android.view.View;\npublic final class qb extends pb { public View.OnClickListener n0; public void l() {} }\n",
            encoding="utf8",
        )
        test_classes = out / "test-classes"
        test_classes.mkdir()
        test_cp = os.pathsep.join([str(classes), cp])
        test_sources = [
            *map(str, stubs_dir.rglob("*.java")),
            str(repo / "tests/MenuAndPlayerBadgeTest.java"),
            str(repo / "tests/SettingsChecks.java"),
            str(repo / "tests/StreamSelectionChecks.java"),
            str(repo / "tests/NativeQualityPageChecks.java"),
        ]
        tjavac = out / "test-javac.args"
        tjavac.write_text(
            "\n".join('"' + str(a).replace("\\", "/") + '"' for a in [
                "--release", "21", "-encoding", "UTF-8",
                "-cp", test_cp, "-d", str(test_classes), *test_sources
            ]),
            encoding="utf8",
        )
        subprocess.run([javac_exe, "@" + str(tjavac)], check=True)

        # Run JVM tests with stubbed Looper? Note: PlayerBadgeBinder initializes Handler(Looper.getMainLooper())
        # so we place a minimal test-only android.os.Looper/Handler shim ahead of android.jar if needed.
        shim_dir = out / "android-shim"
        (shim_dir / "android/os").mkdir(parents=True)
        (shim_dir / "android/os/Looper.java").write_text(
            "package android.os;\npublic final class Looper { private static final Looper MAIN = new Looper(); public static Looper getMainLooper() { return MAIN; } public static Looper myLooper() { return MAIN; } }\n",
            encoding="utf8",
        )
        (shim_dir / "android/os/Handler.java").write_text(
            "package android.os;\npublic class Handler { public Handler(Looper l) {} public boolean post(Runnable r) { r.run(); return true; } public boolean postDelayed(Runnable r, long ms) { return true; } public void removeCallbacks(Runnable r) {} }\n",
            encoding="utf8",
        )
        shim_classes = out / "shim-classes"
        shim_classes.mkdir()
        subprocess.run([
            javac_exe, "--release", "21", "-d", str(shim_classes),
            str(shim_dir / "android/os/Looper.java"),
            str(shim_dir / "android/os/Handler.java"),
        ], check=True)

        run_cp = os.pathsep.join([str(shim_classes), str(test_classes), str(classes), cp])
        test_cmd = [java_exe, "-cp", run_cp, "com.excent.audioenhancer.MenuAndPlayerBadgeTest"]
        if args.backdrop_host_jar:
            test_cmd.append(str(args.backdrop_host_jar))
        run_java(test_cmd[1:], "menu-test")
        for suite in ("SettingsChecks", "StreamSelectionChecks", "NativeQualityPageChecks"):
            run_java(["-cp", run_cp, "com.excent.audioenhancer." + suite], suite)

        if args.apk:
            aapt2 = args.sdk / "build-tools/37.0.0" / ("aapt2.exe" if os.name == "nt" else "aapt2")
            verify_apk_contract(args.apk, aapt2)

        print("ALL VERIFICATION CHECKS PASSED (isolated temp build clean).")


if __name__ == "__main__":
    main()
