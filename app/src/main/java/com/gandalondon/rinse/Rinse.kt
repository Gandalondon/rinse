package com.gandalondon.rinse

import android.content.Context
import com.gandalondon.rinse.hc.Dishwasher
import com.gandalondon.rinse.hc.Upkeep
import com.gandalondon.rinse.system.CheckWorker
import com.gandalondon.rinse.system.Notify
import com.gandalondon.rinse.system.RinseWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One shared store and dishwasher, plus the step that pushes every change to the widget and notifications. */
object Rinse {
    @Volatile private var store: Store? = null
    @Volatile private var dw: Dishwasher? = null

    fun store(c: Context): Store = store ?: synchronized(this) { store ?: Store(c).also { store = it } }
    fun dishwasher(c: Context): Dishwasher = dw ?: synchronized(this) { dw ?: Dishwasher(store(c)).also { dw = it } }

    /** [schedule] false: do not touch the background check (used by the check itself). */
    suspend fun refresh(c: Context, schedule: Boolean = true): Snapshot =
        withContext(Dispatchers.IO) { dishwasher(c).refresh() }.also { publish(c, it, schedule) }

    /** [fromOutside] is true for the widget and tile: problems then also arrive as a notification. */
    suspend fun start(c: Context, fromOutside: Boolean = false): Snapshot {
        store(c).snapshot = store(c).snapshot.copy(phase = Phase.Starting, programKey = store(c).program)
        publish(c, store(c).snapshot)
        val snap = withContext(Dispatchers.IO) { dishwasher(c).start() }
        publish(c, snap, schedule = false)
        if (snap.phase == Phase.Running) CheckWorker.scheduleFor(c, snap.endAt, replace = true)
        if (fromOutside && snap.phase == Phase.Blocked) Notify.problem(c, snap)
        return snap
    }

    suspend fun stop(c: Context): Snapshot = withContext(Dispatchers.IO) { dishwasher(c).stop() }.also { publish(c, it) }

    /** Emptied: Clean is over, back to the start screen. For when the door was not seen open. */
    fun emptied(c: Context): Snapshot {
        val s = store(c)
        s.emptied = true
        return Snapshot(Phase.Idle, s.program).also { s.snapshot = it; publish(c, it) }
    }

    /** Already done: clears the salt, rinse aid, filter and care message from the app, widget and notification. */
    fun dismissUpkeep(c: Context) {
        store(c).dismissUpkeep()
        Notify.clear(c)
        RinseWidget.updateAll(c, store(c).snapshot)
    }

    fun publish(c: Context, snap: Snapshot, schedule: Boolean = true) {
        RinseWidget.updateAll(c, snap)
        when (snap.phase) {
            Phase.Running -> if (schedule) CheckWorker.scheduleFor(c, snap.endAt)
            Phase.Done -> {
                val s = store(c)
                if (s.notifiedEnd != snap.endAt) {
                    s.notifiedEnd = snap.endAt
                    Notify.clean(c, snap)
                }
            }
            // Unloaded: drop the Clean notification, unless it still says what to top up.
            Phase.Idle -> Notify.clear(c, keepDone = store(c).upkeep.isNotEmpty())
            else -> {}
        }
    }

    /** The one sentence each screen leads with. No small print. */
    fun statement(c: Context, snap: Snapshot, widget: Boolean = false): String {
        val s = store(c)
        val up = Upkeep.phrase(s.upkeep)
        val prog = Programs.name(s.program)
        return when (snap.phase) {
            Phase.Unlinked -> "Link your dishwasher."
            Phase.Idle -> when {
                up != null && widget -> "$up, then tap to start."
                up != null -> "$up, then start $prog."
                widget -> "Tap to start $prog."
                else -> {
                    val delay = if (s.program == Programs.ECO50) CheapEnergy.delaySeconds() * 1000 else 0
                    val start = System.currentTimeMillis() + delay
                    s.minutes(s.program)?.let { m ->
                        val done = time(start + m * 60_000L)
                        if (delay > 0) "$prog, starts ${time(start)}, done by $done." else "$prog, done by $done."
                    } ?: if (delay > 0) "$prog, starts ${time(start)}." else "$prog tonight."
                }
            }
            Phase.Starting -> "Starting ${Programs.name(snap.programKey)}."
            Phase.Running -> if (snap.startAt > System.currentTimeMillis()) "Waiting, starts at ${time(snap.startAt)}."
                else "Washing, done at ${time(snap.endAt)}."
            Phase.Done -> if (up != null) "Clean. $up." else "Clean."
            Phase.Blocked -> snap.head
        }
    }

    fun time(ms: Long): String = SimpleDateFormat("HH:mm", Locale.UK).format(Date(ms + 30_000)) // nearest minute

    fun duration(minutes: Long): String = "${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')}"

    fun left(snap: Snapshot): String =
        duration(((snap.endAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)) + " left"

    /** "Done at 05:10" for an idle machine, if we know how long the programme takes. */
    fun doneAt(c: Context, key: String): String? =
        store(c).minutes(key)?.let { "Done at " + time(System.currentTimeMillis() + it * 60_000L) }
}
