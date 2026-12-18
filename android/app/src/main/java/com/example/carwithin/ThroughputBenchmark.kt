// SPDX-License-Identifier: AGPL-3.0-only
package com.example.carwithin

/**
 * Sweeps target frame rates and bitrates and reports how many frames the
 * instrument actually received in each step.
 *
 * The measurement is the encoder's output count per second, which is what the
 * instrument decodes, so a step that cannot hold its target shows up as a gap
 * between the target and the measured rate.  Each step runs long enough for the
 * encoder to settle, then the steady-state seconds are averaged.
 */
internal class ThroughputBenchmark(
    private val fpsSteps: List<Int>,
    private val bitrateSteps: List<Int>,
    private val settleSeconds: Int = 2,
    private val measureSeconds: Int = 5,
    private val onStep: (index: Int, total: Int, fps: Int, bitrate: Int) -> Unit,
    private val onResult: (Result) -> Unit,
) {
    data class Row(
        val fps: Int,
        val bitrate: Int,
        val measuredFps: Double,
        val kilobytesPerSecond: Double,
        val statusFrames: Int,
        val ok: Boolean,
    )

    data class Result(val rows: List<Row>) {
        val best: Row? get() = rows.filter { it.ok }.maxByOrNull { it.measuredFps }
        fun summary(): String = buildString {
            append("帧率基准测试结果\n")
            rows.forEach { row ->
                append(
                    String.format(
                        java.util.Locale.US,
                        "目标 %2d FPS @ %4d kbps → 实测 %5.1f FPS · %6.1f KiB/s%s\n",
                        row.fps, row.bitrate / 1000, row.measuredFps, row.kilobytesPerSecond,
                        if (row.ok) "" else "（未达标）",
                    )
                )
            }
            best?.let {
                append(
                    String.format(
                        java.util.Locale.US,
                        "最高可用：%d FPS @ %d kbps（实测 %.1f FPS）",
                        it.fps, it.bitrate / 1000, it.measuredFps,
                    )
                )
            }
        }
    }

    private val rows = mutableListOf<Row>()
    private var stepIndex = 0
    private var fps = 0
    private var bitrate = 0
    private var second = 0
    private var frames = 0
    private var bytes = 0L
    private var status = 0

    val totalSteps: Int get() = fpsSteps.size * bitrateSteps.size

    /** True while another step is pending. */
    fun hasNext(): Boolean = stepIndex < totalSteps

    fun nextProfile(base: StreamProfile): StreamProfile {
        fps = fpsSteps[stepIndex / bitrateSteps.size]
        bitrate = bitrateSteps[stepIndex % bitrateSteps.size]
        second = 0
        frames = 0
        bytes = 0
        status = 0
        onStep(stepIndex + 1, totalSteps, fps, bitrate)
        return StreamProfile(
            base.width(), base.height(), fps, bitrate, base.rotation(),
            base.scale(), base.codec(), base.jpegQuality(), base.transport(),
        )
    }

    /** Feed one second of throughput.  Returns true when the step is complete. */
    fun onThroughput(encodedFrames: Int, byteCount: Long, statusFrames: Int): Boolean {
        second++
        if (second <= settleSeconds) return false
        frames += encodedFrames
        bytes += byteCount
        status += statusFrames
        if (second < settleSeconds + measureSeconds) return false

        val measured = frames.toDouble() / measureSeconds
        rows.add(
            Row(
                fps = fps,
                bitrate = bitrate,
                measuredFps = measured,
                kilobytesPerSecond = bytes / 1024.0 / measureSeconds,
                statusFrames = status,
                ok = measured >= fps * 0.85,
            )
        )
        stepIndex++
        if (!hasNext()) onResult(Result(rows.toList()))
        return true
    }

    fun cancel() {
        stepIndex = totalSteps
    }
}
