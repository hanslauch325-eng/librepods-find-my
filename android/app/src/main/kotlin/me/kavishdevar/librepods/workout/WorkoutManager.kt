package me.kavishdevar.librepods.workout

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import kotlin.time.Instant

/**
 * Herzfrequenz-Zonen eines Workouts: [from] inklusive, [to] exklusiv.
 *
 * Die Grenzen sind bewusst fest und decken den plausiblen Messbereich der AirPods ab
 * (30–180 bpm). Werte außerhalb zählen in keine Zone, bleiben aber im Graphen sichtbar.
 */
enum class HeartRateZone(val from: Int, val to: Int) {
    ZONE_30_60(30, 60),
    ZONE_60_90(60, 90),
    ZONE_90_120(90, 120),
    ZONE_120_150(120, 150),
    ZONE_150_180(150, 180);

    /** Anzeige-Label, z. B. `30–60`. */
    val label: String get() = "$from–$to"

    /** ARGB-Farbe der Zone – auch für die Segmente der Notification. */
    val argb: Int
        get() = when (this) {
            ZONE_30_60 -> 0xFF34C759.toInt()     // grün
            ZONE_60_90 -> 0xFFFFCC00.toInt()     // gelb
            ZONE_90_120 -> 0xFFFF9500.toInt()    // orange
            ZONE_120_150 -> 0xFFFF3B30.toInt()   // rot
            ZONE_150_180 -> 0xFF0A0A0A.toInt()   // schwarz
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
 * Zustand eines Workouts.
 *
 * [samples] enthält jede Messung (eine pro Sekunde, wie sie das Gerät liefert) – daraus
 * entstehen Graph und Zonen. [zoneCounts] wird inkrementell mitgeführt, damit die
 * Prozentwerte nicht bei jedem Frame über alle Messwerte laufen müssen.
 */
data class WorkoutState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val samples: List<WorkoutSample> = emptyList(),
    val zoneCounts: List<Int> = List(HeartRateZone.entries.size) { 0 },
) {
    val running: Boolean get() = active && !paused

    /** Gemessene Sekunden – ein Messwert je Sekunde. */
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
 * Hält das laufende Workout.
 *
 * Der Manager lebt als Singleton in der Application, damit Service (Messung,
 * Benachrichtigung) und UI (Workout-Screen) denselben Zustand sehen – ohne Binder oder
 * Datenbank-Roundtrip. Die einzelnen Messwerte landen zusätzlich wie bisher in der
 * Herzfrequenz-Datenbank.
 */
class WorkoutManager {
    private val _state = MutableStateFlow(WorkoutState())
    val state: StateFlow<WorkoutState> = _state.asStateFlow()

    /** Startet ein neues Workout und verwirft die Werte des vorherigen. */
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
     * Beendet das Workout. Die Messwerte bleiben erhalten, damit Graph und Zonen nach
     * dem Stoppen noch ausgewertet werden können.
     */
    fun stop() {
        _state.update { it.copy(active = false, paused = false) }
    }

    /** Nimmt eine Messung auf – nur wenn das Workout gerade läuft. */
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
