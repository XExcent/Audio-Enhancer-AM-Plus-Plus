package com.excent.audioenhancer.sing

/** Compare actual input/output progress against the counters captured for this activation. */
internal class ActivationProbe(private val input: Long, private val output: Long) {
    fun diagnose(received: Long, separated: Long, vocal: Float, accompaniment: Float,
                 inputDiagnostic: () -> String?): String? = when {
        received == input -> "人声分离尚未收到音频：" + (inputDiagnostic() ?: "音频处理链未安装")
        separated == output -> "人声分离正在等待模型输出。"
        vocal == 1f && accompaniment == 1f -> "人声与伴奏均为 100%，当前听到的是原声。请调低人声音量。"
        else -> null
    }
}
