package com.gandalondon.rinse

import android.content.Context
import org.json.JSONObject

enum class Phase { Unlinked, Idle, Starting, Running, Done, Blocked }

/**
 * What the dishwasher is doing, as last seen. Cached so the widget and tile
 * can draw instantly without a network call.
 */
data class Snapshot(
    val phase: Phase,
    val programKey: String = Programs.ECO50,
    val endAt: Long = 0,          // Running: estimated finish. Done: when it finished.
    val progress: Int = 0,        // 0..100 while running
    val head: String = "",        // Blocked: big word
    val body: String = "",        // Blocked: the fix
    val retryStart: Boolean = false, // Blocked: Try again re-tries the start
    val startAt: Long = 0,        // Running: when a delayed start begins (cheap energy)
) {
    fun toJson(): String = JSONObject()
        .put("phase", phase.name).put("program", programKey).put("endAt", endAt)
        .put("progress", progress).put("head", head).put("body", body).put("retry", retryStart).put("startAt", startAt)
        .toString()

    companion object {
        fun fromJson(s: String?): Snapshot? = try {
            val j = JSONObject(s ?: return null)
            Snapshot(
                Phase.valueOf(j.getString("phase")), j.optString("program", Programs.ECO50),
                j.optLong("endAt"), j.optInt("progress"), j.optString("head"), j.optString("body"),
                j.optBoolean("retry"), j.optLong("startAt"),
            )
        } catch (_: Exception) { null }
    }
}

class Store(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("rinse", Context.MODE_PRIVATE)

    var accessToken: String?
        get() = p.getString("access", null)
        set(v) = p.edit().putString("access", v).apply()
    var refreshToken: String?
        get() = p.getString("refresh", null)
        set(v) = p.edit().putString("refresh", v).apply()
    var tokenExpiresAt: Long
        get() = p.getLong("expires", 0)
        set(v) = p.edit().putLong("expires", v).apply()

    var haId: String?
        get() = p.getString("haId", null)
        set(v) = p.edit().putString("haId", v).apply()
    var haName: String
        get() = p.getString("haName", null) ?: "the dishwasher"
        set(v) = p.edit().putString("haName", v).apply()

    var snapshot: Snapshot
        get() = Snapshot.fromJson(p.getString("snapshot", null))
            ?: Snapshot(if (accessToken == null) Phase.Unlinked else Phase.Idle)
        set(v) = p.edit().putString("snapshot", v.toJson()).apply()

    /** The finish time we last notified about, so each cycle notifies once. */
    var notifiedEnd: Long
        get() = p.getLong("notifiedEnd", 0)
        set(v) = p.edit().putLong("notifiedEnd", v).apply()

    /** Emptied was tapped: do not show Clean again until another wash has run. */
    var emptied: Boolean
        get() = p.getBoolean("emptied", false)
        set(v) = p.edit().putBoolean("emptied", v).apply()

    /** Upkeep alerts heard from the dishwasher (event keys), minus any marked as already done. */
    var upkeep: Set<String>
        get() = (p.getStringSet("upkeep", emptySet()) ?: emptySet()).filterNot { isMuted(it) }.toSet()
        set(v) = p.edit().putStringSet("upkeep", HashSet(v)).apply()

    /** Already done: drops every alert showing now, and ignores the same ones for two weeks. */
    fun dismissUpkeep() {
        val until = System.currentTimeMillis() + 14 * 24 * 3_600_000L
        val e = p.edit()
        // A wash blocked by no salt is never ignored: that one stops the machine.
        upkeep.filterNot { it.endsWith("ProgramBlockedSaltLack") }.forEach { e.putLong("mute_$it", until) }
        e.putStringSet("upkeep", HashSet()).apply()
    }

    private fun isMuted(key: String) = System.currentTimeMillis() < p.getLong("mute_$key", 0)

    /** Learned programme lengths in minutes, keyed by programme. */
    fun minutes(key: String): Int? =
        p.getInt("min_$key", 0).takeIf { it > 0 } ?: Programs.defaultMinutes(key)

    fun learnMinutes(key: String, minutes: Int) {
        if (minutes in 10..600) p.edit().putInt("min_$key", minutes).apply()
    }

    /** A one-off programme for tonight. Expires at noon the next day, or once used. */
    var tonight: String?
        get() = if (System.currentTimeMillis() < p.getLong("tonightUntil", 0)) p.getString("tonight", null) else null
        set(v) {
            val e = p.edit().putString("tonight", v)
            if (v == null) e.putLong("tonightUntil", 0) else e.putLong("tonightUntil", nextNoon())
            e.apply()
        }

    val program: String get() = tonight ?: Programs.ECO50

    fun signOut() {
        p.edit().remove("access").remove("refresh").remove("expires").apply()
        snapshot = Snapshot(Phase.Unlinked)
    }

    private fun nextNoon(): Long {
        val c = java.util.Calendar.getInstance()
        if (c.get(java.util.Calendar.HOUR_OF_DAY) >= 12) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
        c.set(java.util.Calendar.HOUR_OF_DAY, 12)
        c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0)
        return c.timeInMillis
    }
}

/** Cheap energy runs 23:30 to 05:30. Before 23:30 a start waits for it; inside it, a start is immediate. */
object CheapEnergy {
    private const val OPEN = 23 * 60 + 30
    private const val CLOSE = 5 * 60 + 30

    /** Seconds to wait before starting, or 0 to start now. */
    fun delaySeconds(now: Long = System.currentTimeMillis()): Long {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val m = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
        if (m >= OPEN || m < CLOSE) return 0
        val open = (c.clone() as java.util.Calendar).apply {
            set(java.util.Calendar.HOUR_OF_DAY, 23); set(java.util.Calendar.MINUTE, 30)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        // Round up to whole minutes so the start is never before 23:30 (and always reads 23:30).
        val seconds = (open.timeInMillis - now + 999) / 1000
        return (seconds + 59) / 60 * 60
    }
}

object Programs {
    const val ECO50 = "Dishcare.Dishwasher.Program.Eco50"

    private val names = mapOf(
        "Eco50" to "Eco 50", "Auto1" to "Auto 35–45", "Auto2" to "Auto 45–65", "Auto3" to "Auto 65–75",
        "Quick45" to "Quick 45", "Quick65" to "Quick 65", "Intensiv70" to "Intensive 70",
        "Intensiv45" to "Intensive 45", "IntensivPower" to "Intensive power", "Normal65" to "Normal 65",
        "Normal45" to "Normal 45", "Glas40" to "Glass 40", "GlassCare" to "Glass care",
        "NightWash" to "Night wash", "PreRinse" to "Pre-rinse", "AutoHalfLoad" to "Auto half load",
        "MagicDaily" to "Magic daily", "Super60" to "Super 60", "Kurz60" to "Short 60",
        "ExpressSparkle65" to "Express sparkle 65", "MachineCare" to "Machine care",
        "SteamFresh" to "Steam fresh", "MaximumCleaning" to "Maximum cleaning", "MixedLoad" to "Mixed load",
    )

    fun name(key: String): String {
        val short = key.substringAfterLast('.')
        return names[short] ?: short.replace(Regex("(?<=[a-z])(?=[A-Z0-9])"), " ")
            .lowercase().replaceFirstChar { it.uppercase() }
    }

    fun defaultMinutes(key: String): Int? = if (key == ECO50) 290 else null
}
