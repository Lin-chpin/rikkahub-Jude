package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SentinelConfig(
    val enabled: Boolean = false,
    val guideAccepted: Boolean = false,
    val minIntervalMinutes: Int = 5,
    val maxIntervalMinutes: Int = 15,
    val visionTimeoutSeconds: Int = 60,
    val generationTimeoutSeconds: Int = 180,
    val verifiedVisionKey: String = "",
    val blockedPackages: Set<String> = emptySet(),
) {
    fun normalized(): SentinelConfig {
        val normalizedMin = minIntervalMinutes.coerceIn(1, 24 * 60)
        val normalizedTimeout = generationTimeoutSeconds.coerceIn(30, 600)
        return copy(
            minIntervalMinutes = normalizedMin,
            maxIntervalMinutes = maxIntervalMinutes.coerceIn(normalizedMin, 7 * 24 * 60),
            generationTimeoutSeconds = normalizedTimeout,
            visionTimeoutSeconds = visionTimeoutSeconds.coerceIn(5, normalizedTimeout),
            blockedPackages = blockedPackages.map(String::trim).filter(String::isNotEmpty).toSet(),
        )
    }
}

/** Persistent cycle state, distinct from permission to use the tool. */
@Serializable
data class SentinelState(
    val active: Boolean = false,
    val consecutiveRounds: Int = 0,
    val revision: Long = 0,
    val anchorAtMillis: Long = 0,
    val ordinaryNotBeforeMillis: Long = 0,
    val pauseReason: String? = null,
) {
    fun enter(now: Long) = copy(
        active = true,
        consecutiveRounds = consecutiveRounds + 1,
        anchorAtMillis = now,
        ordinaryNotBeforeMillis = 0,
        pauseReason = null,
    )
    fun exit(now: Long, reason: String? = null) = copy(
        active = false, consecutiveRounds = 0, anchorAtMillis = now,
        ordinaryNotBeforeMillis = 0, pauseReason = reason,
    )
    fun invalidate() = copy(revision = revision + 1)
    fun canObserve(now: Long) = pauseReason == null && (active || now >= ordinaryNotBeforeMillis)
}

fun HeartbeatConfig.forCurrentCycle(state: SentinelState): HeartbeatConfig =
    if (enabled && sentinel.enabled && state.active && state.pauseReason == null) copy(
        minIntervalMinutes = sentinel.minIntervalMinutes,
        maxIntervalMinutes = sentinel.maxIntervalMinutes,
        generationTimeoutSeconds = sentinel.generationTimeoutSeconds,
    ) else this

internal fun Json.decodeSentinelState(raw: String): SentinelState =
    decodeFromString<SentinelState>(raw).also {
        require(it.consecutiveRounds >= 0 && (!it.active || it.consecutiveRounds > 0))
    }
