package com.excent.audioenhancer.atmos

import java.io.File
import java.io.IOException
import java.util.Properties

internal enum class AtmosRenderMode(val key: String, val label: String, val nativeId: Int) {
    BINAURAL("BINAURAL", "双耳渲染（推荐）", OpenJocDecoder.RENDER_BINAURAL),
    STEREO("STEREO", "双声道降混（低负载）", OpenJocDecoder.RENDER_STEREO),
}

internal enum class AtmosHrtf(val key: String, val label: String, val nativeId: Int) {
    SADIE_D1_KU100("D1", "SADIE II D1 / KU100（默认）", OpenJocDecoder.HRTF_SADIE_D1_KU100),
    SADIE_D2_KEMAR("D2", "SADIE II D2 / KEMAR", OpenJocDecoder.HRTF_SADIE_D2_KEMAR),
}

/** Preferences of the module; nothing here depends on the host or on a session. */
internal data class AtmosConfig(
    val renderMode: AtmosRenderMode = AtmosRenderMode.BINAURAL,
    val hrtf: AtmosHrtf = AtmosHrtf.SADIE_D1_KU100,
    val lfeDualMono: Boolean = false,
    val outputGainDb: Float = 0f,
    val headphonesOnly: Boolean = true,
    /** Take the playback of subscription tracks over from the host player. Off until the user turns it on. */
    val takeover: Boolean = false,
    /** Ceiling of the encrypted asset cache, in MiB. */
    val cacheLimitMb: Int = DEFAULT_CACHE_MB,
) {
    val cacheLimitBytes: Long
        get() = cacheLimitMb.coerceIn(MIN_CACHE_MB, MAX_CACHE_MB) * 1024L * 1024L

    fun sanitized(): AtmosConfig = copy(
        outputGainDb = PcmShaper.clampGainDb(outputGainDb),
        cacheLimitMb = cacheLimitMb.coerceIn(MIN_CACHE_MB, MAX_CACHE_MB),
    )

    fun toRenderConfig(): OpenJocRenderConfig = OpenJocRenderConfig(
        renderMode = renderMode.nativeId,
        hrtfPreset = hrtf.nativeId,
        lfeDualMono = renderMode == AtmosRenderMode.BINAURAL && lfeDualMono,
    )

    @Throws(IOException::class)
    fun encode(): ByteArray {
        val values = Properties()
        values.setProperty("version", SCHEMA_VERSION)
        values.setProperty("headphonesOnly", headphonesOnly.toString())
        values.setProperty("renderMode", renderMode.key)
        values.setProperty("hrtf", hrtf.key)
        values.setProperty("lfeDualMono", lfeDualMono.toString())
        values.setProperty("outputGainDb", outputGainDb.toString())
        values.setProperty("takeover", takeover.toString())
        values.setProperty("cacheLimitMb", cacheLimitMb.toString())
        val out = java.io.ByteArrayOutputStream()
        values.store(out, null)
        return out.toByteArray()
    }

    companion object {
        const val SCHEMA_VERSION = "1"
        const val MIN_CACHE_MB = 128
        const val MAX_CACHE_MB = 4096
        const val DEFAULT_CACHE_MB = 512

        /** Offered cache ceilings; one Atmos track is about 6 MiB per minute. */
        val CACHE_CHOICES_MB = intArrayOf(256, 512, 1024, 2048)

        @JvmStatic
        @Throws(IOException::class)
        fun decode(bytes: ByteArray): AtmosConfig {
            val values = Properties()
            values.load(java.io.ByteArrayInputStream(bytes))
            fun text(key: String) = values.getProperty(key)?.trim().orEmpty()
            return AtmosConfig(
                headphonesOnly = text("headphonesOnly") != "false",
                renderMode = AtmosRenderMode.values().firstOrNull { it.key == text("renderMode") }
                    ?: AtmosRenderMode.BINAURAL,
                hrtf = AtmosHrtf.values().firstOrNull { it.key == text("hrtf") } ?: AtmosHrtf.SADIE_D1_KU100,
                lfeDualMono = text("lfeDualMono") == "true",
                outputGainDb = text("outputGainDb").toFloatOrNull() ?: 0f,
                takeover = text("takeover") == "true",
                cacheLimitMb = text("cacheLimitMb").toIntOrNull() ?: DEFAULT_CACHE_MB,
            ).sanitized()
        }
    }
}

/** Persists [AtmosConfig] atomically next to the other module settings. */
internal class AtmosConfigStore(directory: File) {
    private val file = File(directory, "atmos-v1.properties")

    @Synchronized
    @Throws(IOException::class)
    fun read(): AtmosConfig {
        if (!file.isFile) return AtmosConfig()
        return AtmosConfig.decode(file.readBytes())
    }

    @Synchronized
    @Throws(IOException::class)
    fun write(config: AtmosConfig) {
        val directory = file.parentFile ?: throw IOException("配置目录缺失")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建配置目录")
        val staging = File.createTempFile("atmos-", ".tmp", directory)
        try {
            staging.writeBytes(config.sanitized().encode())
            java.nio.file.Files.move(staging.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staging.delete()
        }
    }
}
