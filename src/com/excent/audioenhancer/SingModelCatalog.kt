/*
 * Model catalog metadata reused from Sing for Android / Francasio/sing-android-weights-db
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended with exact Git-LFS SHA-256 verification and update discovery for AM++ (2026-12-09).
 */
package com.excent.audioenhancer

import org.francasio.sing.audio.backend.SingModelSpec
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

enum class SingModelIntegrity {
    MISSING,
    SIZE_MISMATCH,
    CORRUPTED,
    READY
}

data class SingModelVersion(
    val precision: String,
    val fileName: String,
    val format: String,
    val sizeBytes: Long,
    val sha256: String,
    val description: String,
    val url: String = SingModelCatalog.HF_BASE_URL + fileName
) {
    val isOnnx: Boolean get() = format.equals("onnx", ignoreCase = true) || fileName.endsWith(".onnx", true)
    val isMnn: Boolean get() = format.equals("mnn", ignoreCase = true) || fileName.endsWith(".mnn", true)
    val isVinet: Boolean get() = format.equals("vinet", ignoreCase = true) || fileName.endsWith(".vinet", true)
    val sizeMb: Double get() = sizeBytes.toDouble() / (1024.0 * 1024.0)

    val engineKey: String
        get() = when {
            isVinet -> "native"
            isMnn -> "mnn"
            else -> "onnx"
        }

    val engineBadge: String
        get() = when {
            isVinet -> "Native"
            isMnn -> "MNN"
            else -> "ONNX"
        }

    val precisionBadge: String
        get() = precision.uppercase()

    val shortDisplayTitle: String
        get() = when {
            isVinet -> "原生引擎 FP32"
            precision.equals("qdq16", ignoreCase = true) -> "$engineBadge INT16 QDQ"
            else -> "$engineBadge ${precision.uppercase()}"
        }

    val sizeFormatted: String
        get() = if (sizeBytes > 0L) String.format(java.util.Locale.US, "%.1f MB", sizeBytes / 1_000_000.0) else "未知大小"
}

data class SingModelEntry(
    val id: String,
    val name: String,
    val description: String,
    val fftSize: Int,
    val numBins: Int,
    val compensation: Float,
    val isInstrumental: Boolean,
    val isTimeDomain: Boolean,
    val isVrModel: Boolean,
    val keepsBackingVocals: Boolean,
    val blockSize: Int,
    val sampleRate: Int,
    val versions: List<SingModelVersion>
) {
    val isDefaultModel: Boolean
        get() = id.equals("uvr_mdxnet_1", ignoreCase = true)

    val isViNNetModel: Boolean
        get() = isTimeDomain || id.startsWith("apple_sing", ignoreCase = true) ||
            versions.any { it.isVinet }

    val familyName: String
        get() = when {
            isViNNetModel -> "Vi-NNet"
            isVrModel -> "VR 3-Band"
            else -> "MDX-NET"
        }

    val targetStemKey: String
        get() = if (isInstrumental) "instrumental" else "vocal"

    val targetStemLabel: String
        get() = if (isInstrumental) "伴奏输出" else "人声输出"
    fun toModelSpec(version: SingModelVersion): SingModelSpec = SingModelSpec(
        id = id,
        name = name,
        fileName = version.fileName,
        precision = version.precision,
        fftSize = fftSize,
        numBins = numBins,
        compensation = compensation,
        isInstrumental = isInstrumental,
        isTimeDomain = isTimeDomain,
        isVrModel = isVrModel,
        isNativeEngine = version.isVinet,
        isMnnEngine = version.isMnn,
        blockSize = blockSize,
        sampleRate = sampleRate
    )
}

data class SingCatalogSnapshot(
    val version: Int,
    val models: List<SingModelEntry>
) {
    fun findModel(modelId: String): SingModelEntry? =
        models.firstOrNull { it.id == modelId }

    fun findVersion(modelId: String, fileName: String): SingModelVersion? =
        findModel(modelId)?.versions?.firstOrNull { it.fileName == fileName }
}

/**
 * Upstream v3 plus two independently pinned, opt-in UVR release models.
 */
object SingModelCatalog {
    const val CATALOG_VERSION = 3
    const val HF_BASE_URL = "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/"
    const val REMOTE_CATALOG_URL = HF_BASE_URL + "models.json"
    const val REMOTE_LFS_TREE_URL = "https://huggingface.co/api/models/Francasio/sing-android-weights-db/tree/main"

    private const val UVR_RELEASE = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/"

    private fun uvr(id: String, name: String, author: String, compensation: Float, size: Long, hash: String): SingModelEntry {
        val file = "$name.onnx"
        return SingModelEntry(
            id = id, name = name, description = "$author 训练的人声模型。点按下载时从 UVR 的 GitHub 发布页获取。",
            fftSize = 7680, numBins = 3072, compensation = compensation, isInstrumental = false,
            isTimeDomain = false, isVrModel = false, keepsBackingVocals = false, blockSize = 0, sampleRate = 44100,
            versions = listOf(SingModelVersion("fp32", file, "onnx", size, hash, "", UVR_RELEASE + file))
        )
    }

    private val supplemental = listOf(
        uvr("uvr_voc_ft", "UVR-MDX-NET-Voc_FT", "Anjok07 和 aufr33", 1.021f, 66762490L,
            "534b2070fcc7df514b13ef660dc8cbb328679c2374d04354a5c42bb14ecce111"),
        uvr("kim_vocal_2", "Kim_Vocal_2", "KimberleyJensen", 1.009f, 66759214L,
            "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b")
    )
    internal fun isUvrRelease(url: String) = supplemental.any { it.versions.single().url == url }

    // The network catalog cannot remove or redefine the local release pins.
    internal fun withSupplemental(source: SingCatalogSnapshot): SingCatalogSnapshot {
        val extra = supplemental.filter { source.findModel(it.id) == null }
        return if (extra.isEmpty()) source else source.copy(models = source.models + extra)
    }

    val KNOWN_SHA256: Map<String, Pair<Long, String>> = linkedMapOf(
        "UVR_MDXNET_1_9703_qdq16.onnx" to (14953687L to "c19f65e7dffc1491649b2db28840c68fc0605bf1c4a0be2ea363b36f2d68c982"),
        "UVR_MDXNET_1_9703_fp16.onnx" to (14871285L to "05cf0ad7faec2ef445bba2ded5278cc8140a328cfae24738989490ddefdf6a54"),
        "UVR_MDXNET_1_9703.onnx" to (29704436L to "e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc"),
        "UVR_MDXNET_1_9703_fp16.mnn" to (14927872L to "a044b896bf031d19bed7ea93ac0899c29a2e86c35be2410a33608b991d677084"),
        "UVR_MDXNET_1_9703_fp32.mnn" to (29734476L to "026536bc24cde0401901aab31bca7da1cb5e21ba7cfbaf03349f44f7f582e787"),

        "Kim_Inst_qdq16.onnx" to (33479205L to "478d4bed56aab22174eb7543681f9507f5546ebf822c88974842164f8a2d1b58"),
        "Kim_Inst_fp16.onnx" to (33398745L to "e4570660715266d13a9a06c1a54e9d2075b9393da1cc73807cc786f5fe6ff458"),
        "Kim_Inst.onnx" to (66759214L to "86b1940e7122fbdd2beadc65507cbff6c352d79012a8a7e60d56db98532af5f7"),
        "Kim_Inst_fp16.mnn" to (33475920L to "85bc4f6930745eef6241849f1e1dfb514e5b2d969fb80e4f796fa5ed1b8ece76"),
        "Kim_Inst_fp32.mnn" to (66794140L to "19bde1312304356d1d7ad1ec025e820e2f173a3765567f5fd3fbd1ab66e92080"),

        "12_SP-UVR-3B-44100_qdq16.onnx" to (16055020L to "d84131e0412e18903c18fc8064847e7c3b1eb37f735e7cbff5427f6032b6abf2"),
        "12_SP-UVR-3B-44100_fp16.onnx" to (15913584L to "6626d1ce1eaf0a38699b1f737a1f6876764459aa1de9bc84e6cebc8ca4b44f87"),
        "12_SP-UVR-3B-44100.onnx" to (31710459L to "e32eb6dd0222833709165ca5dc1487a8b9458fb9f31dbc713b3ca01ae2ea7a50"),
        "12_SP-UVR-3B-44100_fp16.mnn" to (15908948L to "18bb122b20a05b15ce49d8970c9bb88affdcb203e6de391aef49316290beb2cd"),

        "UVR_MDXNET_KARA_qdq16.onnx" to (14953986L to "b51524d17f4364646848a48befcf028071c9aac266a98adf6b59fca63068cb45"),
        "UVR_MDXNET_KARA_fp16.onnx" to (14871587L to "518a6c27aa189cc872c5c3b3644c04d12531dd2e8480a7616bf949ae0b9a846f"),
        "UVR_MDXNET_KARA.onnx" to (29704738L to "4e1cddd765cac6a55785cf28938d02b4ca100cf9ad84d9d86ff1118a50fff8fe"),
        "UVR_MDXNET_KARA_fp16.mnn" to (14928548L to "a7295694e200faefb241d751fed676249e63fc193f0d358c78995f59b5385377"),

        "UVR_MDXNET_KARA_2_qdq16.onnx" to (26493259L to "cb9eb6d44bcf70431c09ad9d36cd31eff8818c4bbf52450d3921cda81e9fa4cb"),
        "UVR_MDXNET_KARA_2_fp16.onnx" to (26412801L to "2bebf0b77b3347e0e44cad872e352ca9ae82204244aa47f513de4e04a8f866f9"),
        "UVR_MDXNET_KARA_2.onnx" to (52787030L to "c05b3b7a3ab73362c85511dd0386ad173f28570e23ce1d8d3f87391396a85c08"),
        "UVR_MDXNET_KARA_2_fp16.mnn" to (26472360L to "2a771920eea255fe1b43ee9b1a860af3fc7b436cfe7f891b8279c45b7ed50a4f"),

        "vi_nnet_fp32.vinet" to (30386316L to "0a88d710faad69d24b45a77d2ffadb55b9ef2982cf9af0c7c57606643aec8a29")
    )

    @JvmStatic
    fun validFileName(name: String): Boolean =
        name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,199}\\.(onnx|mnn|vinet)", RegexOption.IGNORE_CASE))

    @JvmStatic
    fun validDigest(hash: String): Boolean = hash.matches(Regex("[0-9a-fA-F]{64}"))

    /** Geometry supported by the actual fixed-size DSP pipelines, independent of model provenance. */
    @JvmStatic
    fun validGeometry(spec: SingModelSpec): Boolean {
        if (spec.sampleRate != 44100 || !spec.compensation.isFinite() || spec.compensation <= 0f ||
            spec.compensation > 4f || (spec.isTimeDomain && spec.isVrModel)) return false
        return when {
            spec.isTimeDomain -> spec.blockSize == 4096 && spec.fftSize == 0 && spec.numBins == 0
            spec.isVrModel -> !spec.isInstrumental && spec.blockSize == 0 && spec.fftSize == 768 && spec.numBins == 769
            else -> spec.blockSize == 0 && ((spec.fftSize == 6144 && spec.numBins == 2048) ||
                (spec.fftSize == 7680 && spec.numBins == 3072) || (spec.fftSize == 5120 && spec.numBins == 2048))
        }
    }

    @JvmStatic
    fun validResolvedModel(entry: SingModelEntry, version: SingModelVersion): Boolean {
        val pin = supplemental.firstOrNull { it.id == entry.id ||
            it.versions.single().fileName.equals(version.fileName, true) }
        if (pin != null) return entry == pin && version == pin.versions.single()
        if (!validFileName(version.fileName) || version.sizeBytes <= 0L ||
            !validDigest(version.sha256) || version.url != HF_BASE_URL + version.fileName ||
            !version.fileName.endsWith("." + version.format, true)) return false
        val precision = version.precision.lowercase()
        return validGeometry(entry.toModelSpec(version)) && when (version.format.lowercase()) {
            "vinet" -> entry.isTimeDomain && precision == "fp32"
            "mnn" -> !entry.isTimeDomain && precision in setOf("fp16", "fp32")
            "onnx" -> !entry.isTimeDomain && precision in setOf("fp16", "fp32", "qdq16")
            else -> false
        }
    }

    @JvmStatic
    fun validCatalogReplacement(previous: SingCatalogSnapshot, next: SingCatalogSnapshot): Boolean {
        if (next.version < previous.version || next.models.isEmpty()) return false
        val files = HashSet<String>()
        val ids = HashSet<String>()
        if (!next.models.all { model ->
            ids.add(model.id) && model.versions.isNotEmpty() && model.versions.all {
                files.add(it.fileName) && validResolvedModel(model, it)
            }
        }) return false
        return previous.models.all { model ->
            val replacement = next.findModel(model.id)
            replacement != null && model.versions.all { v -> replacement.versions.any { it.fileName == v.fileName } }
        }
    }

    private fun ver(precision: String, fileName: String, format: String): SingModelVersion {
        val meta = KNOWN_SHA256[fileName] ?: (0L to "")
        return SingModelVersion(
            precision = precision,
            fileName = fileName,
            format = format,
            sizeBytes = meta.first,
            sha256 = meta.second,
            description = ""
        )
    }

    @JvmStatic
    fun builtInCatalog(): SingCatalogSnapshot = SingCatalogSnapshot(
        version = CATALOG_VERSION,
        models = listOf(
            SingModelEntry(
                id = "uvr_mdxnet_1",
                name = "UVR-MDX-NET 1 9703",
                description = "适合日常跟唱，可分别调节人声和伴奏的音量。",
                fftSize = 6144,
                numBins = 2048,
                compensation = 1.035f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_1_9703_fp16.onnx", "onnx"),
                    ver("qdq16", "UVR_MDXNET_1_9703_qdq16.onnx", "onnx"),
                    ver("fp32", "UVR_MDXNET_1_9703.onnx", "onnx"),
                    ver("fp16", "UVR_MDXNET_1_9703_fp16.mnn", "mnn"),
                    ver("fp32", "UVR_MDXNET_1_9703_fp32.mnn", "mnn")
                )
            ),
            SingModelEntry(
                id = "kim_inst",
                name = "Kim Instrumental",
                description = "以提取伴奏为主，适合需要降低原唱音量的歌曲。",
                fftSize = 7680,
                numBins = 3072,
                compensation = 1.02f,
                isInstrumental = true,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "Kim_Inst_fp16.onnx", "onnx"),
                    ver("qdq16", "Kim_Inst_qdq16.onnx", "onnx"),
                    ver("fp32", "Kim_Inst.onnx", "onnx"),
                    ver("fp16", "Kim_Inst_fp16.mnn", "mnn"),
                    ver("fp32", "Kim_Inst_fp32.mnn", "mnn")
                )
            ),
            SingModelEntry(
                id = "vr_3b_44100",
                name = "12_SP-UVR-3B (VR 3-Band)",
                description = "分别处理低、中、高三个频段，再合成人声。",
                fftSize = 768,
                numBins = 769,
                compensation = 1.0f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = true,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "12_SP-UVR-3B-44100_fp16.onnx", "onnx"),
                    ver("qdq16", "12_SP-UVR-3B-44100_qdq16.onnx", "onnx"),
                    ver("fp32", "12_SP-UVR-3B-44100.onnx", "onnx"),
                    ver("fp16", "12_SP-UVR-3B-44100_fp16.mnn", "mnn")
                )
            ),
            SingModelEntry(
                id = "uvr_mdxnet_kara",
                name = "UVR-MDX-NET Karaoke",
                description = "以伴奏为主，降低主唱音量时尽量保留和声。",
                fftSize = 6144,
                numBins = 2048,
                compensation = 1.035f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = true,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_KARA_fp16.onnx", "onnx"),
                    ver("qdq16", "UVR_MDXNET_KARA_qdq16.onnx", "onnx"),
                    ver("fp32", "UVR_MDXNET_KARA.onnx", "onnx"),
                    ver("fp16", "UVR_MDXNET_KARA_fp16.mnn", "mnn")
                )
            ),
            SingModelEntry(
                id = "uvr_mdxnet_kara_2",
                name = "UVR-MDX-NET Karaoke 2",
                description = "单独提取主唱，尽量将和声保留在伴奏中。",
                fftSize = 5120,
                numBins = 2048,
                compensation = 1.065f,
                isInstrumental = true,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = true,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_KARA_2_fp16.onnx", "onnx"),
                    ver("qdq16", "UVR_MDXNET_KARA_2_qdq16.onnx", "onnx"),
                    ver("fp32", "UVR_MDXNET_KARA_2.onnx", "onnx"),
                    ver("fp16", "UVR_MDXNET_KARA_2_fp16.mnn", "mnn")
                )
            ),
            SingModelEntry(
                id = "apple_sing",
                name = "Apple Sing (Vi-NNet)",
                description = "使用 CPU 逐段处理音频，无需 NPU。",
                fftSize = 0,
                numBins = 0,
                compensation = 1.0f,
                isInstrumental = true,
                isTimeDomain = true,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 4096,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp32", "vi_nnet_fp32.vinet", "vinet")
                )
            )
        ) + supplemental
    )

    /**
     * Parses remote HuggingFace `models.json` and merges known or remote-provided SHA-256 digests.
     */
    @JvmStatic
    fun parseCatalogJson(
        jsonText: String,
        lfsChecksums: Map<String, Pair<Long, String>> = emptyMap()
    ): SingCatalogSnapshot {
        val root = MinimalJson.parseObject(jsonText)
        val version = root.intOr("version", CATALOG_VERSION)
        val modelsArr = root.listOrEmpty("models")
        val builtInById = builtInCatalog().models.associateBy { it.id }
        val entries = ArrayList<SingModelEntry>(modelsArr.size)
        for (rawModel in modelsArr) {
            val obj = rawModel as? Map<*, *> ?: return SingCatalogSnapshot(version, emptyList())
            val sourceId = obj.strOr("id", "").trim()
            val id = when (sourceId) {
                "uvr_mdxnet_1_9703" -> "uvr_mdxnet_1"
                "12_sp_uvr_3b_44100" -> "vr_3b_44100"
                else -> sourceId
            }
            // Band-SCNet is explicitly an upstream v1.3+ model; this v1.2
            // native bridge has no implementation of that network or geometry.
            if (sourceId == "band_scnet" && obj["networkType"] == "band_scnet" &&
                obj["minVersion"] == "1.3") continue
            if (id.isEmpty()) return SingCatalogSnapshot(version, emptyList())
            val fallback = builtInById[id]
            // Unknown model IDs must explicitly supply the ABI, not silently inherit MDX defaults.
            val integerFields = listOf("fftSize", "numBins", "sampleRate", "blockSize")
            val networkType = obj["networkType"] as? String
            val targetStem = obj["targetStem"] as? String
            if (networkType != null && networkType !in setOf("stft", "vr_3band", "time_domain") ||
                targetStem != null && targetStem !in setOf("vocal", "instrumental"))
                return SingCatalogSnapshot(version, emptyList())
            val booleanFields = listOf("isInstrumental", "isTimeDomain", "isVrModel", "keepsBackingVocals")
            if (integerFields.any { key ->
                    val x = obj[key]
                    (x == null && fallback == null) || (x != null && (x !is Number ||
                        x.toDouble() < 0 || x.toDouble() > Int.MAX_VALUE || x.toDouble() != x.toInt().toDouble()))
                } || booleanFields.any { key ->
                    val x = obj[key]; (x == null && fallback == null) || (x != null && x !is Boolean)
                } || (fallback == null && obj["compensation"] !is Number) ||
                (obj.containsKey("compensation") && obj["compensation"] !is Number))
                return SingCatalogSnapshot(version, emptyList())
            val versionsArr = obj.listOrEmpty("versions")
            val versions = ArrayList<SingModelVersion>(versionsArr.size)
            for (rawVer in versionsArr) {
                val vObj = rawVer as? Map<*, *> ?: return SingCatalogSnapshot(version, emptyList())
                val fileName = vObj.strOr("file", vObj.strOr("fileName", "")).trim()
                if (!validFileName(fileName)) return SingCatalogSnapshot(version, emptyList())
                val fmt = vObj.strOr("format", "").trim().ifEmpty {
                    when {
                        fileName.endsWith(".mnn", true) -> "mnn"
                        fileName.endsWith(".vinet", true) -> "vinet"
                        else -> "onnx"
                    }
                }
                // Use the independent upstream LFS object identity or the pinned built-in table,
                // never accept an unverified digest supplied only by the catalog.
                val lfs = lfsChecksums[fileName] ?: KNOWN_SHA256[fileName] ?: return SingCatalogSnapshot(version, emptyList())
                val sizeBytes = lfs.first
                val sha256 = lfs.second.lowercase()
                if (sizeBytes <= 0L || !validDigest(sha256)) return SingCatalogSnapshot(version, emptyList())
                val declaredSize = vObj.longOr("sizeBytes", 0L)
                val declaredHash = vObj.strOr("sha256", "").trim()
                if (declaredSize > 0L && declaredSize != sizeBytes) return SingCatalogSnapshot(version, emptyList())
                if (declaredHash.isNotBlank() && !declaredHash.equals(sha256, true)) return SingCatalogSnapshot(version, emptyList())
                if (!fileName.endsWith("." + fmt, true) || fmt.lowercase() !in setOf("onnx", "mnn", "vinet")) return SingCatalogSnapshot(version, emptyList())
                // Ignore arbitrary catalog download endpoints. Only this repository may supply weights.
                val url = HF_BASE_URL + fileName
                versions.add(
                    SingModelVersion(
                        precision = vObj.strOr("precision", "fp32").trim(),
                        fileName = fileName,
                        format = fmt,
                        sizeBytes = sizeBytes,
                        sha256 = sha256,
                        description = vObj.strOr("description", "").trim(),
                        url = url
                    )
                )
            }
            if (versions.isEmpty()) return SingCatalogSnapshot(version, emptyList())
            val entry = SingModelEntry(
                    id = id,
                    name = fallback?.name ?: obj.strOr("name", id),
                    description = fallback?.description ?: obj.strOr("description", ""),
                    fftSize = obj.intOr("fftSize", fallback?.fftSize ?: 6144),
                    numBins = obj.intOr("numBins", fallback?.numBins ?: 2048),
                    compensation = obj.doubleOr("compensation", (fallback?.compensation ?: 1.035f).toDouble()).toFloat(),
                    isInstrumental = obj.boolOr("isInstrumental", targetStem?.let { it == "instrumental" } ?: fallback?.isInstrumental ?: false),
                    isTimeDomain = obj.boolOr("isTimeDomain", networkType?.let { it == "time_domain" } ?: fallback?.isTimeDomain ?: false),
                    isVrModel = obj.boolOr("isVrModel", networkType?.let { it == "vr_3band" } ?: fallback?.isVrModel ?: false),
                    keepsBackingVocals = obj.boolOr("keepsBackingVocals", fallback?.keepsBackingVocals ?: false),
                    blockSize = obj.intOr("blockSize", fallback?.blockSize ?: 0),
                    sampleRate = obj.intOr("sampleRate", fallback?.sampleRate ?: 44100),
                    versions = versions
                )
            if (fallback != null && entry.copy(name = fallback.name, description = fallback.description,
                    versions = fallback.versions) != fallback)
                return SingCatalogSnapshot(version, emptyList())
            val expectedShape = when {
                entry.isTimeDomain -> mapOf("lookaheadSize" to 16384)
                entry.isVrModel -> mapOf("numFrames" to 512, "hopSize" to 512, "chunkSamples" to 261632,
                    "crossfadeSamples" to 0, "hopSamples" to 131072)
                else -> mapOf("numFrames" to 256, "hopSize" to 1024, "chunkSamples" to 261120,
                    "crossfadeSamples" to 44100, "hopSamples" to 217020)
            }
            if (expectedShape.any { (key, expected) -> obj.containsKey(key) &&
                    (obj[key] as? Number)?.toDouble() != expected.toDouble() }) return SingCatalogSnapshot(version, emptyList())
            if (entry.versions.any { !validResolvedModel(entry, it) })
                return SingCatalogSnapshot(version, emptyList())
            entries.add(entry)
        }
        if (entries.map { it.id }.distinct().size != entries.size ||
            entries.flatMap { it.versions }.map { it.fileName }.distinct().size != entries.sumOf { it.versions.size })
            return SingCatalogSnapshot(version, emptyList())
        return SingCatalogSnapshot(version, entries)
    }

    /**
     * Parses HuggingFace `/api/models/.../tree/main` JSON array to extract exact LFS SHA-256 and byte sizes.
     */
    @JvmStatic
    fun parseLfsTreeJson(jsonText: String): Map<String, Pair<Long, String>> {
        val arr = MinimalJson.parseArray(jsonText)
        val out = LinkedHashMap<String, Pair<Long, String>>()
        for (rawItem in arr) {
            val item = rawItem as? Map<*, *> ?: continue
            val path = item.strOr("path", "").trim()
            val lfs = item["lfs"] as? Map<*, *> ?: continue
            val oid = lfs.strOr("oid", "").trim().lowercase()
            val size = lfs.longOr("size", 0L)
            if (validFileName(path) && validDigest(oid) && size > 0L) {
                out[path] = size to oid
            }
        }
        return out
    }

    private fun Map<*, *>.strOr(key: String, def: String): String =
        (this[key] as? String) ?: def

    private fun Map<*, *>.intOr(key: String, def: Int): Int =
        (this[key] as? Number)?.toInt() ?: def

    private fun Map<*, *>.longOr(key: String, def: Long): Long =
        (this[key] as? Number)?.toLong() ?: def

    private fun Map<*, *>.doubleOr(key: String, def: Double): Double =
        (this[key] as? Number)?.toDouble() ?: def

    private fun Map<*, *>.boolOr(key: String, def: Boolean): Boolean =
        (this[key] as? Boolean) ?: def

    private fun Map<*, *>.listOrEmpty(key: String): List<*> =
        (this[key] as? List<*>) ?: emptyList<Any?>()

    /** Minimal zero-dependency RFC-8259 JSON parser (works identically on Android and pure JVM). */
    private object MinimalJson {
        fun parseObject(text: String): Map<String, Any?> {
            val p = Parser(text)
            val v = p.parseValue()
            @Suppress("UNCHECKED_CAST")
            return v as? Map<String, Any?> ?: throw IllegalArgumentException("Expected JSON object")
        }

        fun parseArray(text: String): List<Any?> {
            val p = Parser(text)
            val v = p.parseValue()
            return v as? List<Any?> ?: throw IllegalArgumentException("Expected JSON array")
        }

        private class Parser(private val s: String) {
            private var pos = 0

            fun parseValue(): Any? {
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
                return when (val c = s[pos]) {
                    '{' -> parseObj()
                    '[' -> parseArr()
                    '"' -> parseStr()
                    't' -> { expect("true"); true }
                    'f' -> { expect("false"); false }
                    'n' -> { expect("null"); null }
                    '-', in '0'..'9' -> parseNum()
                    else -> throw IllegalArgumentException("Unexpected JSON char '$c' at $pos")
                }
            }

            private fun parseObj(): Map<String, Any?> {
                pos++ // '{'
                skipWs()
                val map = LinkedHashMap<String, Any?>()
                if (pos < s.length && s[pos] == '}') { pos++; return map }
                while (true) {
                    skipWs()
                    val key = parseStr()
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                    pos++
                    map[key] = parseValue()
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated object")
                    when (s[pos++]) {
                        '}' -> return map
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}")
                    }
                }
            }

            private fun parseArr(): List<Any?> {
                pos++ // '['
                skipWs()
                val list = ArrayList<Any?>()
                if (pos < s.length && s[pos] == ']') { pos++; return list }
                while (true) {
                    list.add(parseValue())
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated array")
                    when (s[pos++]) {
                        ']' -> return list
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or ']' at ${pos - 1}")
                    }
                }
            }

            private fun parseStr(): String {
                if (pos >= s.length || s[pos] != '"') throw IllegalArgumentException("Expected '\"' at $pos")
                pos++
                val sb = StringBuilder()
                while (pos < s.length) {
                    val c = s[pos++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
                throw IllegalArgumentException("Unterminated string")
            }

            private fun parseNum(): Number {
                val start = pos
                if (s[pos] == '-') pos++
                var isFloat = false
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos < s.length && s[pos] == '.') {
                    isFloat = true; pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    isFloat = true; pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                val token = s.substring(start, pos)
                return if (isFloat) token.toDouble() else token.toLong()
            }

            private fun expect(lit: String) {
                if (!s.startsWith(lit, pos)) throw IllegalArgumentException("Expected $lit at $pos")
                pos += lit.length
            }

            private fun skipWs() {
                while (pos < s.length && s[pos] <= ' ') pos++
            }
        }
    }

    /**
     * Picks the best variant of [model] for [profile] and [target].
     */
    @JvmStatic
    fun selectRecommendedVersion(
        model: SingModelEntry,
        profile: SingDeviceProfile,
        target: SingConfig.HardwareTarget
    ): SingModelVersion {
        if (model.versions.size == 1) return model.versions.first()
        fun find(format: String, precision: String): SingModelVersion? =
            model.versions.firstOrNull {
                it.format.equals(format, true) && it.precision.equals(precision, true)
            }

        return when (target) {
            SingConfig.HardwareTarget.NPU -> {
                if (profile.supportsHtpFp16) {
                    find("onnx", "fp16") ?: find("onnx", "qdq16") ?: find("onnx", "fp32")
                } else {
                    find("onnx", "qdq16") ?: find("onnx", "fp16") ?: find("onnx", "fp32")
                }
            }
            SingConfig.HardwareTarget.GPU -> {
                find("mnn", "fp16") ?: find("mnn", "fp32") ?: find("onnx", "fp32")
            }
            SingConfig.HardwareTarget.NNAPI -> {
                find("onnx", "fp16") ?: find("onnx", "fp32") ?: find("mnn", "fp16")
            }
            SingConfig.HardwareTarget.CPU -> {
                find("vinet", "fp32") ?: find("onnx", "fp32") ?: find("mnn", "fp32")
            }
            SingConfig.HardwareTarget.AUTO -> {
                when {
                    profile.supportsHtpFp16 -> find("onnx", "fp16") ?: find("onnx", "qdq16")
                    profile.supportsQnnHtp -> find("onnx", "qdq16") ?: find("onnx", "fp16")
                    else -> find("mnn", "fp16") ?: find("onnx", "fp32") ?: find("vinet", "fp32")
                }
            }
        } ?: model.versions.first()
    }

    @JvmStatic
    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @JvmStatic
    fun verifyIntegrity(file: File, version: SingModelVersion): SingModelIntegrity {
        if (!file.isFile || file.length() <= 0L) return SingModelIntegrity.MISSING
        if (!validFileName(version.fileName) || version.sizeBytes <= 0L || !validDigest(version.sha256))
            return SingModelIntegrity.CORRUPTED
        if (file.length() != version.sizeBytes) {
            return SingModelIntegrity.SIZE_MISMATCH
        }
        run {
            val actual = try {
                computeSha256(file)
            } catch (_: Throwable) {
                return SingModelIntegrity.CORRUPTED
            }
            if (!actual.equals(version.sha256, ignoreCase = true)) {
                return SingModelIntegrity.CORRUPTED
            }
        }
        return SingModelIntegrity.READY
    }
}
