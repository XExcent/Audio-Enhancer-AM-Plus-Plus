"""
Build the plugin in a temporary directory and run its JVM and optional host-contract checks.
"""
from pathlib import Path
import argparse, hashlib, json, os, re, shutil, struct, subprocess, sys, tempfile, zipfile, zlib
from collections import defaultdict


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


def build_synthetic_1629_apk(out: Path, javac_exe: str, java_exe: str, d8_jar: Path, android_jar: Path, kotlin_jars: list[Path]):
    src_dir = out / "synth1629-src"
    cls_dir = out / "synth1629-classes"
    src_dir.mkdir()
    cls_dir.mkdir()
    files = {
        "androidx/databinding/ViewDataBinding.java": """
package androidx.databinding;
import android.view.View;
public abstract class ViewDataBinding {
    public View root;
    protected abstract void exec();
}
""",
        "androidx/databinding/BaseObservable.java": """
package androidx.databinding;
public class BaseObservable {}
""",
        "androidx/navigation/fragment/NavHostFragment.java": """
package androidx.navigation.fragment;
public class NavHostFragment {}
""",
        "com/apple/android/music/common/MinimalSeekBar.java": """
package com.apple.android.music.common;
public class MinimalSeekBar {}
""",
        "com/apple/android/music/common/views/FullWidthAlphaGradientFlexboxLayout.java": """
package com.apple.android.music.common.views;
public class FullWidthAlphaGradientFlexboxLayout {}
""",
        "com/apple/android/music/playback/player/HlsPlaylistData.java": """
package com.apple.android.music.playback.player;
public class HlsPlaylistData {}
""",
        "d0.java": """
import java.util.Map;
import kotlin.Pair;
import com.apple.android.music.playback.player.HlsPlaylistData;
public final class d0 {
    public static Pair<?, ?> a(int variant, Map<?, ?> map) { return null; }
    public static int b() { return 0; }
    public HlsPlaylistData c() { return null; }
}
""",
        "f0.java": """
public final class f0 {
    public String[] a;
    public String[] b;
    public f0() {
        this.a = new String[]{"720p", "HIGH_QUALITY"};
        this.b = new String[]{"LOSSLESS", "HLS"};
    }
}
""",
        "y0.java": """
import androidx.databinding.BaseObservable;
public final class y0 extends BaseObservable {
    public int v;
    public int sr;
    public int bd;
    public int dur;
    public boolean live;
    public String codec;
    public static int sink;
}
""",
        "e0.java": """
import android.content.Context;
public class e0 {
    public Context c() { return null; }
}
""",
        "u0.java": """
import android.view.View;
public final class u0 implements View.OnClickListener {
    @Override public void onClick(View v) {}
}
""",
        "p0.java": """
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.databinding.ViewDataBinding;
import com.apple.android.music.common.MinimalSeekBar;
import com.apple.android.music.common.views.FullWidthAlphaGradientFlexboxLayout;
public abstract class p0 extends ViewDataBinding {
    public MinimalSeekBar sb;
    public ImageView x1;
    public TextView y1;
    public LinearLayout z1;
    public FullWidthAlphaGradientFlexboxLayout k1;
    public y0 m1;
    public e0 r1;
}
""",
        "p1.java": """
public final class p1 extends p0 {
    public u0 clk;
    @Override public void exec() {
        y0 m = this.m1;
        if (m == null) return;
        int acc = (m.live ? 1 : 0) + m.v + m.dur;
        y0.sink = acc;
    }
    public int disclose() {
        y0 m = this.m1;
        String tag = "AudioQualityDisclosure";
        if (m == null) return tag.length();
        y0.sink = tag.length();
        return m.v + m.sr + m.bd;
    }
}
""",
        "p2.java": """
import android.view.View;
public final class p2 extends p0 {
    public View.OnClickListener clk2;
    @Override public void exec() {
        y0 m = this.m1;
        if (m == null) return;
        y0.sink = (m.live ? 1 : 0) + m.v + m.dur;
    }
}
""",
        "n0.java": """
import android.content.Context;
import androidx.navigation.fragment.NavHostFragment;
public final class n0 {
    public static void go(Context ctx, int destId) {}
    public static NavHostFragment host() { return null; }
}
""",
        "x0.java": """
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
public final class x0 {
    public static final class a {
        public a(Context ctx) {}
        public a setPositiveButton(int id, DialogInterface.OnClickListener l) { return this; }
        public a b(CharSequence text, DialogInterface.OnClickListener l) { return this; }
        public Dialog create() { return null; }
    }
}
""",
    }
    java_paths = []
    for rel, code in files.items():
        p = src_dir / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(code.lstrip(), encoding="utf8")
        java_paths.append(str(p))

    synth_cp = os.pathsep.join([str(android_jar), *map(str, kotlin_jars)])
    subprocess.run(
        [javac_exe, "--release", "21", "-encoding", "UTF-8", "-cp", synth_cp, "-d", str(cls_dir), *java_paths],
        check=True,
    )
    synth_zip = out / "synth1629.zip"
    synth_apk = out / "synth1629.apk"
    d8_libs = [v for f in [android_jar, *kotlin_jars] for v in ("--lib", str(f))]
    subprocess.run(
        [
            java_exe, "-cp", str(d8_jar), "com.android.tools.r8.D8",
            "--min-api", "26", *d8_libs, "--output", str(synth_zip),
            *[str(f) for f in sorted(cls_dir.rglob("*.class"))],
        ],
        check=True,
    )
    synth_zip.replace(synth_apk)
    return synth_apk, cls_dir


def parse_dex(data: bytes):
    s_cnt, s_off, t_cnt, t_off, p_cnt, p_off, f_cnt, f_off, m_cnt, m_off, c_cnt, c_off = struct.unpack_from("<12I", data, 56)
    def uleb(o):
        r, sh = 0, 0
        while True:
            b = data[o]; o += 1; r |= (b & 0x7f) << sh
            if not (b & 0x80): return r, o
            sh += 7
    strs = []
    for i in range(s_cnt):
        off = struct.unpack_from("<I", data, s_off + i * 4)[0]
        _, p = uleb(off)
        e = data.index(0, p)
        strs.append(data[p:e].decode("utf-8", "replace"))
    types = [strs[struct.unpack_from("<I", data, t_off + i * 4)[0]] for i in range(t_cnt)]
    protos = []
    for i in range(p_cnt):
        _, ret, po = struct.unpack_from("<3I", data, p_off + i * 12)
        ps = []
        if po:
            cnt = struct.unpack_from("<I", data, po)[0]
            for j in range(cnt):
                ps.append(types[struct.unpack_from("<H", data, po + 4 + j * 2)[0]])
        protos.append("(" + "".join(ps) + ")" + types[ret])
    defined, supers, ifaces = set(), {}, defaultdict(list)
    def_methods, def_fields = defaultdict(set), defaultdict(set)
    for i in range(c_cnt):
        ci, _, sc, ioff, _, _, cdoff, _ = struct.unpack_from("<8I", data, c_off + i * 32)
        cn = types[ci]
        defined.add(cn)
        if sc != 0xFFFFFFFF:
            supers[cn] = types[sc]
        if ioff:
            icnt = struct.unpack_from("<I", data, ioff)[0]
            for j in range(icnt):
                ifaces[cn].append(types[struct.unpack_from("<H", data, ioff + 4 + j * 2)[0]])
        if cdoff:
            p = cdoff
            sf, p = uleb(p); inf, p = uleb(p); dm, p = uleb(p); vm, p = uleb(p)
            idx = 0
            for _ in range(sf):
                d, p = uleb(p); _, p = uleb(p); idx += d
                _, ti, ni = struct.unpack_from("<HHI", data, f_off + idx * 8)
                def_fields[cn].add((strs[ni], types[ti]))
            idx = 0
            for _ in range(inf):
                d, p = uleb(p); _, p = uleb(p); idx += d
                _, ti, ni = struct.unpack_from("<HHI", data, f_off + idx * 8)
                def_fields[cn].add((strs[ni], types[ti]))
            idx = 0
            for _ in range(dm):
                d, p = uleb(p); _, p = uleb(p); _, p = uleb(p); idx += d
                _, pi, ni = struct.unpack_from("<HHI", data, m_off + idx * 8)
                def_methods[cn].add((strs[ni], protos[pi]))
            idx = 0
            for _ in range(vm):
                d, p = uleb(p); _, p = uleb(p); _, p = uleb(p); idx += d
                _, pi, ni = struct.unpack_from("<HHI", data, m_off + idx * 8)
                def_methods[cn].add((strs[ni], protos[pi]))
    ref_types = set(types)
    ref_methods = {(types[ci], strs[ni], protos[pi]) for ci, pi, ni in (struct.unpack_from("<HHI", data, m_off + i * 8) for i in range(m_cnt))}
    ref_fields = {(types[ci], strs[ni], types[ti]) for ci, ti, ni in (struct.unpack_from("<HHI", data, f_off + i * 8) for i in range(f_cnt))}
    return defined, supers, ifaces, def_methods, def_fields, ref_types, ref_methods, ref_fields


def parse_jar_classes(path: Path):
    defined, supers, ifaces = set(), {}, defaultdict(list)
    dm, df = defaultdict(set), defaultdict(set)
    with zipfile.ZipFile(path) as z:
        for name in z.namelist():
            if not name.endswith(".class"):
                continue
            b = z.read(name)
            if b[:4] != b"\xca\xfe\xba\xbe":
                continue
            o = 8
            cp_cnt = struct.unpack_from(">H", b, o)[0]; o += 2
            cp = [None] * cp_cnt
            i = 1
            while i < cp_cnt:
                tag = b[o]; o += 1
                if tag == 1:
                    ln = struct.unpack_from(">H", b, o)[0]; o += 2
                    cp[i] = b[o:o + ln].decode("utf-8", "replace"); o += ln
                elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
                    o += 4
                elif tag in (5, 6):
                    o += 8; i += 1
                elif tag in (7, 8, 16, 19, 20):
                    cp[i] = struct.unpack_from(">H", b, o)[0]; o += 2
                elif tag == 15:
                    o += 3
                else:
                    raise ValueError(f"Unknown cp tag {tag}")
                i += 1
            _, this_c, super_c = struct.unpack_from(">HHH", b, o); o += 6
            cn = "L" + cp[cp[this_c]] + ";"
            defined.add(cn)
            if super_c:
                supers[cn] = "L" + cp[cp[super_c]] + ";"
            icnt = struct.unpack_from(">H", b, o)[0]; o += 2
            for _ in range(icnt):
                ii = struct.unpack_from(">H", b, o)[0]; o += 2
                ifaces[cn].append("L" + cp[cp[ii]] + ";")
            for is_method in (False, True):
                mcnt = struct.unpack_from(">H", b, o)[0]; o += 2
                target = dm if is_method else df
                for _ in range(mcnt):
                    _, ni, di, acnt = struct.unpack_from(">HHHH", b, o); o += 8
                    target[cn].add((cp[ni], cp[di]))
                    for _ in range(acnt):
                        _, aln = struct.unpack_from(">HI", b, o); o += 6 + aln
    return defined, supers, ifaces, dm, df


def verify_plugin_zip(zip_path: Path):
    print(f"==> Verifying plugin package (PluginStore.validateCode/validateDex rules): {zip_path.name}...")
    with zipfile.ZipFile(zip_path) as z:
        names = [e.filename for e in z.infolist()]
        for n in names:
            if not (n == "plugin.json" or n == "code.jar" or n.startswith("assets/")):
                raise AssertionError(f"Unsupported plugin ZIP entry: {n}")
        manifest = json.loads(z.read("plugin.json").decode("utf8"))
        if manifest.get("formatVersion") != 1 or manifest.get("apiVersion") != 1 or manifest.get("minAndroidApi", 0) < 26:
            raise AssertionError(f"Invalid plugin.json manifest: {manifest}")
        entry_desc = "L" + manifest["entryClass"].replace(".", "/") + ";"
        code_bytes = z.read("code.jar")

    import io
    with zipfile.ZipFile(io.BytesIO(code_bytes)) as cz:
        cnames = [e.filename for e in cz.infolist()]
        if "classes.dex" not in cnames:
            raise AssertionError("code.jar missing classes.dex")
        entry_found = False
        dex_blobs = []
        for cn in cnames:
            if not (re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", cn) or cn.startswith("META-INF/")):
                raise AssertionError(f"Illegal code.jar entry: {cn}")
            if cn.endswith(".dex"):
                raw = cz.read(cn)
                if len(raw) < 112 or not re.match(r"dex\n0(?:35|37|38|39|40)\x00", raw[:8].decode("latin1")):
                    raise AssertionError(f"Invalid DEX magic in {cn}")
                file_sz, hdr_sz, endian = struct.unpack_from("<III", raw, 32)
                if file_sz != len(raw) or hdr_sz != 112 or endian != 0x12345678:
                    raise AssertionError(f"Invalid DEX header in {cn}")
                if hashlib.sha1(raw[32:]).digest() != raw[12:32]:
                    raise AssertionError(f"Invalid DEX SHA-1 signature in {cn}")
                if (zlib.adler32(raw[12:]) & 0xFFFFFFFF) != struct.unpack_from("<I", raw, 8)[0]:
                    raise AssertionError(f"Invalid DEX Adler-32 checksum in {cn}")
                defined, _, _, def_methods, _, _, _, _ = parse_dex(raw)
                bundled_sdk = [d for d in defined if d.startswith("Ldev/amenhancer/plugin/api/")]
                if bundled_sdk:
                    raise AssertionError(f"Plugin must not bundle SDK types: {bundled_sdk[:5]}")
                if ("<init>", "()V") in def_methods.get(entry_desc, ()):
                    entry_found = True
                dex_blobs.append((cn, len(raw), len(defined)))
        if not entry_found:
            raise AssertionError(f"Missing entryClass {entry_desc}.<init>()V in code.jar")
    print(f"    Plugin ZIP verified: {zip_path.stat().st_size} B, code.jar {len(code_bytes)} B, dex={dex_blobs}")


def verify_ampp_apk_abi(code_jar_bytes: bytes, ampp_apk: Path, android_jar: Path):
    import io
    a_def, a_sup, a_if, a_dm, a_df = parse_jar_classes(android_jar)
    h_def, h_sup = set(a_def), dict(a_sup)
    h_if = defaultdict(list, {k: list(v) for k, v in a_if.items()})
    h_dm = defaultdict(set, {k: set(v) for k, v in a_dm.items()})
    h_df = defaultdict(set, {k: set(v) for k, v in a_df.items()})

    with zipfile.ZipFile(ampp_apk) as az:
        for nm in az.namelist():
            if not nm.endswith(".dex"):
                continue
            d, s, ii, dm, df, _, _, _ = parse_dex(az.read(nm))
            h_def |= d; h_sup.update(s)
            for k, v in ii.items(): h_if[k].extend(v)
            for k, v in dm.items(): h_dm[k].update(v)
            for k, v in df.items(): h_df[k].update(v)

    p_rt, p_rm, p_rf = set(), set(), set()
    with zipfile.ZipFile(io.BytesIO(code_jar_bytes)) as cz:
        for nm in cz.namelist():
            if not nm.endswith(".dex"):
                continue
            d, s, ii, dm, df, rt, rm, rf = parse_dex(cz.read(nm))
            h_def |= d; h_sup.update(s)
            for k, v in ii.items(): h_if[k].extend(v)
            for k, v in dm.items(): h_dm[k].update(v)
            for k, v in df.items(): h_df[k].update(v)
            p_rt |= rt; p_rm |= rm; p_rf |= rf

    def has_m(c, m, p):
        if c.startswith("["):
            return has_m("Ljava/lang/Object;", m, p)
        seen, q = set(), [c]
        while q:
            cur = q.pop()
            if cur in seen:
                continue
            seen.add(cur)
            if (m, p) in h_dm.get(cur, ()):
                return True
            if cur in h_sup:
                q.append(h_sup[cur])
            q.extend(h_if.get(cur, ()))
        return False

    def has_f(c, f, t):
        seen, q = set(), [c]
        while q:
            cur = q.pop()
            if cur in seen:
                continue
            seen.add(cur)
            if (f, t) in h_df.get(cur, ()):
                return True
            if cur in h_sup:
                q.append(h_sup[cur])
            q.extend(h_if.get(cur, ()))
        return False

    miss_t = [t for t in sorted(p_rt) if t.startswith("L") and t not in h_def]
    miss_m = [(c, m, p) for (c, m, p) in sorted(p_rm) if not has_m(c, m, p)]
    miss_f = [(c, f, t) for (c, f, t) in sorted(p_rf) if not has_f(c, f, t)]
    if miss_t or miss_m or miss_f:
        raise AssertionError(
            f"AM++ ABI mismatch on {ampp_apk.name}: "
            f"missing_types={miss_t[:5]}, missing_methods={miss_m[:5]}, missing_fields={miss_f[:5]}"
        )
    print(f"    AM++ ABI verified against {ampp_apk.name}: 0 missing types, 0 missing methods, 0 missing fields.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--gradle-cache", required=True, type=Path)
    parser.add_argument("--jdk-bin", type=Path, default=None)
    parser.add_argument("--apk", type=Path, default=None)
    parser.add_argument("--backdrop-host-jar", type=Path, default=None)
    parser.add_argument("--plugin-zip", type=Path, default=None)
    parser.add_argument("--openjoc-native", type=Path, help="native build directory containing host, testdata and out")
    parser.add_argument("--ampp-apk", action="append", type=Path, default=[])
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
            "org.jetbrains.kotlin", "org.jetbrains", "com.microsoft.onnxruntime",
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
        source_root = repo / "src"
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
            str(repo / "tests/UsbOutputChecks.java"),
            str(repo / "tests/SingChecks.java"),
            str(repo / "tests/AtmosChecks.java"),
            str(repo / "tests/NowPlayingChecks.java"),
            str(repo / "tests/DolbyCapabilityChecks.java"),
            str(repo / "tests/HostCompatibilityChecks.java"),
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
            (
                "package android.os;\n"
                "public class Handler {\n"
                "    /** Tests run posted work inline, or queue it to check that a caller does not wait. */\n"
                "    public static volatile boolean inline = true;\n"
                "    public static volatile boolean refuse = false;\n"
                "    private static final java.util.ArrayDeque<Runnable> queued = new java.util.ArrayDeque<>();\n"
                "    public Handler(Looper l) {}\n"
                "    public boolean post(Runnable r) {\n"
                "        if (refuse) return false;\n"
                "        if (inline) { r.run(); return true; }\n"
                "        synchronized (queued) { queued.add(r); }\n"
                "        return true;\n"
                "    }\n"
                "    public boolean postDelayed(Runnable r, long ms) { return true; }\n"
                "    public void removeCallbacks(Runnable r) {}\n"
                "    /** Runs what was queued and returns how many jobs that was. */\n"
                "    public static int drain() {\n"
                "        int run = 0;\n"
                "        while (true) {\n"
                "            Runnable job;\n"
                "            synchronized (queued) { job = queued.poll(); }\n"
                "            if (job == null) return run;\n"
                "            job.run();\n"
                "            run++;\n"
                "        }\n"
                "    }\n"
                "}\n"
            ),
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
        for suite in ("SettingsChecks", "StreamSelectionChecks", "NativeQualityPageChecks", "UsbOutputChecks", "SingChecks", "DolbyCapabilityChecks", "NowPlayingChecks"):
            run_java(["-cp", run_cp, "com.excent.audioenhancer." + suite], suite)

        fixtures = "-Datmos.fixtures=" + str(repo / "tests/fixtures")
        openjoc_args = [fixtures, "-cp", run_cp, "com.excent.audioenhancer.AtmosChecks", "--openjoc"]
        if args.openjoc_native:
            native = args.openjoc_native.resolve()
            pack = native / "out/atmos-runtime-1-arm64-v8a.zip"
            openjoc_args.extend([str(native / "host"), str(native / "testdata"), str(pack)])
        run_java(openjoc_args, "OpenJocChecks")

        if args.openjoc_native:
            # The complete Atmos suite: host-independent checks, the native OpenJOC and AMDL
            # bridges (64 protection shapes), and the two-library runtime pack.
            run_java(
                [fixtures, "-Xmx768m", "-cp", run_cp, "com.excent.audioenhancer.AtmosChecks",
                 str(native / "host"), str(native / "testdata"), str(pack)],
                "AtmosChecks",
            )

        d8_jar = args.sdk / "build-tools/37.0.0/lib/d8.jar"
        kotlin_jars = [f for f in refs if "kotlin-stdlib" in f.name]
        synth_apk, synth_classes = build_synthetic_1629_apk(out, javac_exe, java_exe, d8_jar, android, kotlin_jars)
        print("==> Running HostCompatibilityChecks (1626 zero-hint + synthetic 1629 + settings2 + Glasmio + degradation)...")
        run_java(
            ["-cp", run_cp, "com.excent.audioenhancer.HostCompatibilityChecks",
             str(args.apk) if args.apk else "-", str(synth_apk), str(synth_classes)],
            "HostCompatibilityChecks",
        )

        if args.apk:
            aapt2 = args.sdk / "build-tools/37.0.0" / ("aapt2.exe" if os.name == "nt" else "aapt2")
            verify_apk_contract(args.apk, aapt2)

        manifest_ver = json.loads((repo / "plugin.json").read_text(encoding="utf8"))["versionName"]
        cand_zip = repo / f"AudioEnhancer-{manifest_ver}.zip"
        default_zip = args.plugin_zip or (cand_zip if cand_zip.is_file() else None)
        if default_zip:
            verify_plugin_zip(default_zip)
            if args.ampp_apk:
                with zipfile.ZipFile(default_zip) as pz:
                    code_jar_bytes = pz.read("code.jar")
                for ampp_apk in args.ampp_apk:
                    verify_ampp_apk_abi(code_jar_bytes, ampp_apk, android)
        elif args.ampp_apk:
            code_jar_bytes = (out / "code.jar").read_bytes()
            for ampp_apk in args.ampp_apk:
                verify_ampp_apk_abi(code_jar_bytes, ampp_apk, android)

        if args.openjoc_native:
            verify_runtime_pack(pack)

        print("ALL VERIFICATION CHECKS PASSED (isolated temp build clean).")


def verify_runtime_pack(built_pack: Path):
    """What the plugin downloads from the repository is the very pack the checks ran against."""
    repo = Path(__file__).resolve().parent.parent
    published = repo / "runtime" / built_pack.name
    if not published.is_file():
        print(f"    (no {built_pack.name} under runtime/: the download address is not checked)")
        return
    if published.read_bytes() != built_pack.read_bytes():
        raise SystemExit(f"runtime/{built_pack.name} is not the pack that was checked ({built_pack}): publish that one")
    source = (repo / "src/com/excent/audioenhancer/AtmosRuntimeManager.kt").read_text(encoding="utf8")
    # The address is written with the Kotlin constant in it: `$RUNTIME_ASSET`.
    asset = re.search(r'RUNTIME_ASSET\s*=\s*"([^"]+)"', source)
    address = re.search(r'RUNTIME_URL\s*=\s*"([^"]+)"', source)
    if not asset or not address:
        raise SystemExit("RUNTIME_ASSET / RUNTIME_URL not found in AtmosRuntimeManager.kt")
    resolved = address.group(1).replace("$RUNTIME_ASSET", asset.group(1))
    if asset.group(1) != built_pack.name or not resolved.endswith("/runtime/" + built_pack.name):
        raise SystemExit(f"the plugin does not download runtime/{built_pack.name} from the repository: {resolved}")
    print(f"    Runtime pack verified: runtime/{built_pack.name} is the checked pack, {len(published.read_bytes())} B, at {resolved}")


if __name__ == "__main__":
    main()
