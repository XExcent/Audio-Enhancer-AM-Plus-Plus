/*
 * SoC & Hexagon HTP classification adapted from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for Snapdragon 8 Elite Gen 5 / SM8850 (Hexagon V81) and pure-JVM testability (2026-12-09).
 */
package com.excent.audioenhancer

import android.os.Build
import java.io.File

/**
 * Hardware capability profile for Sing inference backend & precision selection.
 */
data class SingDeviceProfile(
    val socName: String,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val isArm64: Boolean,
    val isQualcomm: Boolean,
    val hexagonArch: String?,
    val supportsQnnHtp: Boolean,
    val supportsHtpFp16: Boolean,
    val cpuCores: Int,
    val recommendedThreads: Int
) {
    val recommendedOnnxPrecision: String
        get() = when {
            supportsHtpFp16 -> "fp16"
            supportsQnnHtp -> "qdq16"
            else -> "fp32"
        }

    // Keep the raw platform identifier for diagnostics. Marketing names belong to the
    // chip, not the handset or the model catalog (which can be refreshed remotely).
    val processorLabel: String
        get() {
            val key = socName.uppercase()
            return when {
                "SM8850" in key || "KAANAPALI" in key || "8 ELITE GEN 5" in key -> "骁龙 8 Elite Gen 5"
                "SM8750" in key || key == "PAKALA" -> "骁龙 8 Elite"
                "SM8650" in key || key == "PINEAPPLE" -> "骁龙 8 Gen 3"
                "SM8550" in key || key == "KALAMA" -> "骁龙 8 Gen 2"
                "SM8450" in key || key == "TARO" -> "骁龙 8 Gen 1"
                "SM8350" in key || key == "LAHAINA" -> "骁龙 888"
                key.isBlank() || key == "UNKNOWN" || key.startsWith("ANDROID (") -> "未识别处理器"
                else -> socName
            }
        }

    val summaryText: String
        get() = listOfNotNull(processorLabel, primaryAbi,
            hexagonArch?.takeIf { supportsQnnHtp }?.let { "Hexagon $it" }).joinToString(" · ")

    fun recommendationLabel(version: SingModelVersion, target: SingConfig.HardwareTarget): String? {
        if (version.isVinet) return null
        val npu = target == SingConfig.HardwareTarget.AUTO || target == SingConfig.HardwareTarget.NPU
        if (npu && supportsQnnHtp && version.isOnnx &&
            version.precision.equals(recommendedOnnxPrecision, true)) {
            val chip = processorLabel.takeIf { it.startsWith("骁龙 ") } ?: "高通"
            return "$chip NPU 推荐"
        }
        return when (target) {
            SingConfig.HardwareTarget.AUTO -> "设备推荐"
            SingConfig.HardwareTarget.NPU -> null
            SingConfig.HardwareTarget.CPU -> "CPU 推荐"
            SingConfig.HardwareTarget.GPU -> if (version.isMnn) "GPU 推荐" else null
            SingConfig.HardwareTarget.NNAPI -> "NNAPI 推荐"
        }
    }

    companion object {
        // Known Qualcomm SoC -> Hexagon HTP architecture table (aligned with upstream v1.2 + SM8850/V81).
        private val SOC_TO_HEXAGON: LinkedHashMap<String, String> = linkedMapOf(
            // Snapdragon 8 Elite Gen 5
            "SM8850" to "V81",
            "8 ELITE GEN 5" to "V81",
            "KAANAPALI" to "V81",
            // Snapdragon 8 Elite (Gen 4)
            "SM8750" to "V79",
            "PAKALA" to "V79",
            "SUN" to "V79",
            // Snapdragon 8 Gen 3
            "SM8650" to "V75",
            "PINEAPPLE" to "V75",
            // Snapdragon 8s Gen 4 / 8s Gen 3 / 7+ Gen 3 / 8 Gen 2
            "SM8735" to "V73",
            "SM8635" to "V73",
            "CLIFFS" to "V73",
            "SM7675" to "V73",
            "SM8550" to "V73",
            "KALAMA" to "V73",
            // Snapdragon 8+ Gen 1 / 8 Gen 1 / 7+ Gen 2 / 7 Gen 3 / 7s Gen 2
            "SM8475" to "V69",
            "SM8450" to "V69",
            "TARO" to "V69",
            "CAPE" to "V69",
            "SM7475" to "V69",
            "SM7550" to "V69",
            "SM7450" to "V69",
            // Snapdragon 888 / 888+ / 870 / 865
            "SM8350" to "V68",
            "LAHAINA" to "V68",
            "SM8250" to "V68",
            "KONA" to "V68"
        )

        // Numeric /sys/devices/soc0/soc_id fallbacks for Qualcomm flagship SoCs.
        private val SOC_ID_TO_HEXAGON: Map<String, Pair<String, String>> = mapOf(
            "660" to ("SM8850" to "V81"),
            "618" to ("SM8750" to "V79"),
            "639" to ("SM8750" to "V79"),
            "557" to ("SM8650" to "V75"),
            "614" to ("SM8635" to "V73"),
            "519" to ("SM8550" to "V73"),
            "536" to ("SM8550" to "V73"),
            "457" to ("SM8450" to "V69"),
            "530" to ("SM8475" to "V69"),
            "415" to ("SM8350" to "V68")
        )

        private val FP16_HEXAGON_ARCHS = setOf("V73", "V75", "V79", "V81")

        @JvmStatic
        fun detect(): SingDeviceProfile {
            val socModel = try {
                if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
            } catch (_: Throwable) {
                ""
            }
            val socManufacturer = try {
                if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else ""
            } catch (_: Throwable) {
                ""
            }
            val board = try { Build.BOARD ?: "" } catch (_: Throwable) { "" }
            val hardware = try { Build.HARDWARE ?: "" } catch (_: Throwable) { "" }
            val abis = try {
                val processAbis = if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
                processAbis?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val socId = readSysFile("/sys/devices/soc0/soc_id")
            val cpuInfo = readSysFile("/proc/cpuinfo", maxBytes = 8192)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            return classify(
                socModel = socModel,
                socManufacturer = socManufacturer,
                board = board,
                hardware = hardware,
                cpuInfo = cpuInfo,
                socId = socId,
                supportedAbis = abis,
                cpuCores = cores
            )
        }

        /**
         * Pure-JVM deterministic SoC/ABI classifier (used at runtime and in unit tests).
         */
        @JvmStatic
        fun classify(
            socModel: String,
            socManufacturer: String = "",
            board: String = "",
            hardware: String = "",
            cpuInfo: String = "",
            socId: String = "",
            supportedAbis: List<String> = listOf("arm64-v8a"),
            cpuCores: Int = 8
        ): SingDeviceProfile {
            val abis = supportedAbis.ifEmpty { listOf("arm64-v8a") }
            val primaryAbi = abis.first()
            val isArm64 = primaryAbi == "arm64-v8a" || abis.any { it == "arm64-v8a" }

            val combined = listOf(socModel, socManufacturer, board, hardware, cpuInfo)
                .joinToString(" ")
                .uppercase()

            var matchedSoc: String? = null
            var hexagonArch: String? = null

            val identifiers = combined.split(Regex("[^A-Z0-9]+")).toSet()
            for ((token, arch) in SOC_TO_HEXAGON) {
                // Match codenames as whole tokens (SUN must not match SAMSUNG).
                // Part numbers may include suffixes, e.g. SM8850-AD.
                val found = if (token.startsWith("SM") || ' ' in token) token in combined else token in identifiers
                if (found) {
                    matchedSoc = token
                    hexagonArch = arch
                    break
                }
            }
            if (hexagonArch == null && socId.isNotBlank()) {
                val mapped = SOC_ID_TO_HEXAGON[socId.trim()]
                if (mapped != null) {
                    matchedSoc = mapped.first
                    hexagonArch = mapped.second
                }
            }

            val isQualcomm = hexagonArch != null ||
                combined.contains("QUALCOMM") ||
                combined.contains("QTI") ||
                combined.contains("QCOM") ||
                combined.contains("SNAPDRAGON") ||
                Regex("\\bSM[0-9]{4}\\b").containsMatchIn(combined)

            val supportsQnnHtp = isArm64 && isQualcomm && hexagonArch != null
            val supportsHtpFp16 = supportsQnnHtp && hexagonArch in FP16_HEXAGON_ARCHS
            val displaySoc = when {
                socModel.isNotBlank() && !socModel.equals("unknown", true) -> socModel.trim()
                matchedSoc != null -> matchedSoc
                hardware.isNotBlank() -> hardware.trim()
                board.isNotBlank() -> board.trim()
                else -> "Android ($primaryAbi)"
            }
            val safeCores = cpuCores.coerceAtLeast(1)
            val recommendedThreads = (safeCores / 2).coerceIn(2, 6)

            return SingDeviceProfile(
                socName = displaySoc,
                primaryAbi = primaryAbi,
                supportedAbis = abis,
                isArm64 = isArm64,
                isQualcomm = isQualcomm,
                hexagonArch = hexagonArch,
                supportsQnnHtp = supportsQnnHtp,
                supportsHtpFp16 = supportsHtpFp16,
                cpuCores = safeCores,
                recommendedThreads = recommendedThreads
            )
        }

        private fun readSysFile(path: String, maxBytes: Int = 256): String {
            return try {
                val f = File(path)
                if (!f.isFile || !f.canRead()) return ""
                f.inputStream().use { input ->
                    val buf = ByteArray(maxBytes)
                    val n = input.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8).trim()
                }
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
