package io.github.sneedster.harmonicast

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

enum class TransitionMode(val label: String) {
    OFF("Off"), GAPLESS("Gapless"), SMART("Smart")
}

data class TransitionSettings(
    val mode: TransitionMode = TransitionMode.SMART,
    val maxSeconds: Int = 8,
    val levelVolume: Boolean = false,
) {
    fun save(storage: ProfileStorage) {
        storage.write(mapOf(
            "local.transitionMode" to mode.name,
            "local.transitionSeconds" to maxSeconds.coerceIn(2, 12).toString(),
            "local.levelVolume" to levelVolume.toString(),
        ))
    }

    companion object {
        fun read(storage: ProfileStorage) = TransitionSettings(
            TransitionMode.entries.firstOrNull { it.name == storage.read("local.transitionMode") } ?: TransitionMode.SMART,
            storage.read("local.transitionSeconds")?.toIntOrNull()?.takeIf { it in 2..12 } ?: 8,
            storage.read("local.levelVolume") == "true",
        )
    }
}

/** Time measured IN from an edge. The protected part of a track begins at foregroundMs. */
internal data class AudioEdge(val quietMs: Int, val foregroundMs: Int)
internal data class TrackEdges(val intro: AudioEdge, val outro: AudioEdge)

internal data class TrackSound(
    val durationMs: Long,
    val albumId: String?,
    val disc: Int?,
    val number: Int?,
    val gainDb: Double? = null,
    val peak: Double? = null,
    val albumGainDb: Double? = null,
    val albumPeak: Double? = null,
    val edges: TrackEdges? = null,
) {
    /** Preserve the mastering relationship within an ordered album. Never amplify. */
    fun level(album: Boolean): Float {
        val gain = (if (album) albumGainDb else gainDb)?.takeIf { it.isFinite() } ?: return 1f
        val peakValue = (if (album) albumPeak else peak)?.takeIf { it.isFinite() && it > 0.0 }
        return minOf(10.0.pow(gain.coerceIn(-24.0, 0.0) / 20.0), 1.0 / (peakValue ?: 1.0)).toFloat()
    }

    fun followedBy(next: TrackSound): Boolean {
        if (albumId.isNullOrBlank() || albumId != next.albumId) return false
        // Incomplete numbering on a shared album is a reason to preserve the join.
        if (number == null || next.number == null || disc == null || next.disc == null) return true
        return disc == next.disc && number + 1 == next.number ||
            disc + 1 == next.disc && next.number == 1
    }
}

/** A null plan means a normal, uninterrupted Media3 playlist transition. */
internal data class BlendPlan(
    val overlapMs: Long,
    val startMs: Long,
    val endMs: Long,
    val protectAttack: Boolean,
    val protectEnding: Boolean,
    val incomingDurationMs: Long? = null,
) {
    /** Use the actual media clock so a pause does not advance the envelopes. */
    fun gains(elapsedMs: Long): Pair<Float, Float> {
        val fraction = ((elapsedMs - startMs).toDouble() / (endMs - startMs)).coerceIn(0.0, 1.0)
        val angle = fraction * PI / 2
        // When only one edge is soft, leave the hard attack or ending intact.
        val outgoing = if (protectEnding) 1f else cos(angle).toFloat()
        val incoming = if (protectAttack) 1f else sin(angle).toFloat()
        return outgoing to incoming
    }
}

internal object SmartTransitions {
    private const val STEP_MS = 100
    private const val MAX_CELLS = 72_000 // Two hours at ten measurements per second.

    /** Plex reports one level per 100 ms. Never infer silence from missing samples. */
    fun analyze(curve: String, durationMs: Long): TrackEdges? {
        if (durationMs !in 20_000L..(MAX_CELLS * STEP_MS).toLong() || curve.length > MAX_CELLS * 16) return null
        val levels = FloatArray((durationMs / STEP_MS).toInt() + 5)
        var count = 0
        val histogram = IntArray(41)
        var audible = 0
        for (line in curve.lineSequence()) {
            if (line.isBlank()) continue
            if (count == levels.size) return null
            val value = line.trim().toFloatOrNull()?.takeIf { it.isFinite() && it in -160f..8f } ?: return null
            levels[count++] = value
            if (value > -39f) {
                histogram[(-value).toInt().coerceIn(0, 40)]++
                audible++
            }
        }
        if (kotlin.math.abs(count * STEP_MS - durationMs) > 500 || audible < 50) return null
        // Use the loudest fifth as the reference so long ambient passages and
        // different mastering levels do not all look like digital silence.
        var seen = 0
        val reference = -histogram.indices.first { seen += histogram[it]; seen * 5 >= audible }
        val quiet = (reference - 20).coerceIn(-38, -32)
        val foreground = maxOf(quiet + 3, reference - 7)
        fun edge(reverse: Boolean): AudioEdge {
            var sound = -1
            val limit = minOf(120, count / 4)
            for (i in 0 until limit) {
                val db = levels[if (reverse) count - 1 - i else i]
                if (sound == -1 && db > quiet) sound = i
                // A single strong hit, even after a pause, must be protected.
                if (db >= foreground) return AudioEdge(maxOf(0, sound) * STEP_MS, i * STEP_MS)
            }
            return AudioEdge((if (sound == -1) limit else sound) * STEP_MS, limit * STEP_MS)
        }
        return TrackEdges(edge(false), edge(true))
    }

    fun plan(outgoing: TrackSound?, incoming: TrackSound?, settings: TransitionSettings): BlendPlan? {
        if (settings.mode != TransitionMode.SMART || outgoing == null || incoming == null ||
            outgoing.followedBy(incoming) || minOf(outgoing.durationMs, incoming.durationMs) < 20_000) return null
        val tail = outgoing.edges?.outro ?: return null
        val head = incoming.edges?.intro ?: return null
        val softOut = tail.foregroundMs - tail.quietMs
        val softIn = head.foregroundMs - head.quietMs
        // Align the quiet regions and share at most 2.4 seconds of the quieter
        // musical material. Never mix two foreground passages over each other.
        val shared = minOf(2_400, (softOut + softIn) * 2 / 3)
        val overlap = minOf((tail.quietMs + head.quietMs + shared).toLong(),
            settings.maxSeconds.coerceIn(2, 12) * 1000L, minOf(outgoing.durationMs, incoming.durationMs) / 4)
        if (overlap < 500) return null
        val start = (head.quietMs - 150L).coerceIn(0, overlap - 200)
        val end = (overlap - tail.quietMs + 150L).coerceIn(start + 200, overlap)
        return BlendPlan(overlap, start, end, protectAttack = softIn < 300, protectEnding = softOut < 300,
            incomingDurationMs = incoming.durationMs)
    }
}
