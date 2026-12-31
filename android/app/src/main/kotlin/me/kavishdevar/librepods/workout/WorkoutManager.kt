package me.kavishdevar.librepods.workout

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import kotlin.time.Instant

/**
 * Heart-rate zones for a workout: [from] inclusive, [to] exclusive.
 *
 * The bounds are intentionally fixed and cover the plausible AirPods measurement range
 * (30–180 bpm). Values outside this range do not count toward any zone, but remain visible
 * in the graph.
 */
enum class HeartRateZone(val from: Int, val to: Int) {
    ZONE_30_60(30, 60),
    ZONE_60_90(60, 90),
    ZONE_90_120(90, 120),
    ZONE_120_150(120, 150),
    ZONE_150_180(150, 180);

    /** Display label, e.g. `30–60`. */
    val label: String get() = "$from–$to"

    /** ARGB color of the zone — also used for the notification segments. */
    val argb: Int
        get() = when (this) {
            ZONE_30_60 -> 0xFF34C759.toInt()     // green
            ZONE_60_90 -> 0xFFFFCC00.toInt()     // yellow
            ZONE_90_120 -> 0xFFFF9500.toInt()    // orange
            ZONE_120_150 -> 0xFFFF3B30.toInt()   // red
            ZONE_150_180 -> 0xFF0A0A0A.toInt()   // black
        }

    companion object {
        fun of(bpm: Int): HeartRateZone? = entries.firstOrNull { bpm >= it.from && bpm < it.to }
    }
}

data class WorkoutSample(
    val timestamp: Instant,
    val bpm: Int
)

/**
 * State of a workout.
 *
 * [samples] contains every reading (one per second, as delivered by the device) — the graph
 * and zones are derived from this. [zoneCounts] is maintained incrementally so percentages
 * do not need to iterate over all samples on every frame.
 */
data class WorkoutState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val samples: List<WorkoutSample> = emptyList(),
    val zoneCounts: List<Int> = List(HeartRateZone.entries.size) { 0 },
) {
    val running: Boolean get() = active && !paused

    /** Measured seconds — one reading per second. */
    val measuredSeconds: Int get() = samples.size

    val latestBpm: Int? get() = samples.lastOrNull()?.bpm

    val averageBpm: Int? get() = if (samples.isEmpty()) null else samples.sumOf { it.bpm } / samples.size

    val maxBpm: Int? get() = samples.maxOfOrNull { it.bpm }

    val minBpm: Int? get() = samples.minOfOrNull { it.bpm }

    fun zoneCount(zone: HeartRateZone): Int = zoneCounts.getOrElse(zone.ordinal) { 0 }

    fun zonePercent(zone: HeartRateZone): Float {
        val total = measuredSeconds
        return if (total == 0) 0f else zoneCount(zone) * 100f / total
    }
}

/**
 * Holds the active workout.
 *
 * The manager lives as a singleton in the Application so the service (measurement,
 * notification) and UI (workout screen) share the same state — without a Binder or
 * database round trip. Individual readings are still stored in the heart-rate database
 * as before.
 */
class WorkoutManager {
    private val _state = MutableStateFlow(WorkoutState())
    val state: StateFlow<WorkoutState> = _state.asStateFlow()

    /** Starts a new workout and discards the previous workout's readings. */
    fun start() {
        _state.value = WorkoutState(active = true)
    }

    fun pause() {
        _state.update { if (it.active) it.copy(paused = true) else it }
    }

    fun resume() {
        _state.update { if (it.active) it.copy(paused = false) else it }
    }

    /**
     * Ends the workout. Readings are retained so the graph and zones can still be
     * reviewed after stopping.
     */
    fun stop() {
        _state.update { it.copy(active = false, paused = false) }
    }

    /** Records a measurement — only while the workout is running. */
    fun record(sample: HeartRateSample) {
        _state.update { state ->
            if (!state.running) return@update state

            val counts = state.zoneCounts.toMutableList()
            HeartRateZone.of(sample.bpm)?.let { zone ->
                counts[zone.ordinal] = counts[zone.ordinal] + 1
            }

            state.copy(
                samples = state.samples + WorkoutSample(sample.timestamp, sample.bpm),
                zoneCounts = counts
            )
        }
    }
}
