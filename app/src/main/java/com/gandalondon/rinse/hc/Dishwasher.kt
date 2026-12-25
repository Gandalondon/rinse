package com.gandalondon.rinse.hc

import com.gandalondon.rinse.CheapEnergy
import com.gandalondon.rinse.Phase
import com.gandalondon.rinse.Programs
import com.gandalondon.rinse.Snapshot
import com.gandalondon.rinse.Store
import org.json.JSONArray
import org.json.JSONObject

/** Reads and drives the one dishwasher on the account. All calls block: run on Dispatchers.IO. */
class Dishwasher(private val store: Store) {

    val api = HomeConnect(store)

    private val ha get() = "/api/homeappliances/${store.haId}"

    /** After sign-in: find the dishwasher on the account (ignores the oven). */
    fun findDishwasher(): Boolean {
        val list = api.get("/api/homeappliances").getJSONObject("data").getJSONArray("homeappliances")
        for (i in 0 until list.length()) {
            val a = list.getJSONObject(i)
            if (a.optString("type") == "Dishwasher") {
                store.haId = a.getString("haId")
                store.haName = a.optString("name").ifEmpty { "the dishwasher" }
                return true
            }
        }
        return false
    }

    /** Fetches the current state and caches it. Never throws: problems become a Blocked snapshot. */
    fun refresh(): Snapshot {
        // Emptied was tapped: the dishwasher may go on saying Finished, but Clean is over.
        val snap = guard { read() }.let {
            if (it.phase == Phase.Done && store.emptied) Snapshot(Phase.Idle, store.program) else it
        }
        store.snapshot = snap
        return snap
    }

    private fun read(): Snapshot {
        if (store.haId == null && !findDishwasher()) return noDishwasher()
        val appliance = api.get(ha).getJSONObject("data")
        val prev = store.snapshot
        // A wash we were tracking has ended and Ran has dropped off Wi-Fi: it is clean, not offline.
        if (!appliance.optBoolean("connected", true)) {
            return if (washEnded(prev)) done(prev) else offline()
        }

        val status = statusMap()
        val op = status["BSH.Common.Status.OperationState"]?.toString()?.substringAfterLast('.') ?: "Ready"
        val door = status["BSH.Common.Status.DoorState"]?.toString()?.substringAfterLast('.')
        return when (op) {
            "Run", "DelayedStart", "Pause" -> { opState = op; running() }
            "Finished" -> if (door == "Open") Snapshot(Phase.Idle, store.program) else done(prev)
            "ActionRequired", "Error" -> Snapshot(
                Phase.Blocked, head = "${store.haName} needs you. Check its display.",
            )
            // Ran switches itself off after a wash. It stays Clean until the door is opened
            // (unloading), so a stale Black widget can never start a second wash.
            else -> if (washEnded(prev) && door != "Open") done(prev) else Snapshot(Phase.Idle, store.program)
        }
    }

    /** We were tracking a wash (or already showing Clean) that should be over by now. */
    private fun washEnded(prev: Snapshot): Boolean = when (prev.phase) {
        // Clean lasts until Emptied is tapped, the door is seen open, or 18:00 that day at the latest (Ran often sleeps
        // through the unloading, so the door is not always seen). A wash ending after 18:00 keeps 12 hours.
        Phase.Done -> now() < cleanUntil(prev.endAt)
        Phase.Running -> now() > prev.endAt - 15 * 60_000L         // finishing or finished
        else -> false
    }

    private fun cleanUntil(endAt: Long): Long {
        val c = java.util.Calendar.getInstance().apply {
            timeInMillis = endAt
            set(java.util.Calendar.HOUR_OF_DAY, 18); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        return if (c.timeInMillis > endAt) c.timeInMillis else endAt + 12 * 3_600_000L
    }

    private fun done(prev: Snapshot): Snapshot {
        val endAt = if (prev.phase == Phase.Done || prev.phase == Phase.Running) prev.endAt.coerceAtMost(now()) else now()
        return Snapshot(Phase.Done, prev.programKey, endAt = endAt)
    }

    private var opState = ""

    private fun running(): Snapshot {
        store.emptied = false // a new wash, so Clean can show again
        val active = api.get("$ha/programs/active").getJSONObject("data")
        val key = active.optString("key").ifEmpty { store.snapshot.programKey }
        val opts = options(active.optJSONArray("options"))
        val remaining = (opts["BSH.Common.Option.RemainingProgramTime"] as? Number)?.toLong()
        val startIn = (opts["BSH.Common.Option.StartInRelative"] as? Number)?.toLong() ?: 0
        val progress = (opts["BSH.Common.Option.ProgramProgress"] as? Number)?.toInt() ?: 0
        val total = (opts["BSH.Common.Option.EstimatedTotalProgramTime"] as? Number)?.toLong()

        // Learn how long this programme really takes, so Idle can say "Done at".
        if (total != null) store.learnMinutes(key, (total / 60).toInt())
        else if (remaining != null && progress in 1..30) store.learnMinutes(key, (remaining / 60 / (1 - progress / 100.0)).toInt())

        val minutes = (store.minutes(key) ?: 120) * 60_000L
        // Waiting for cheap energy: starts later, ends a programme-length after that.
        val delayed = opState == "DelayedStart"
        val prev = store.snapshot
        val startAt = when {
            delayed && startIn > 0 -> now() + startIn * 1000
            delayed && prev.startAt > now() -> prev.startAt
            else -> 0
        }
        val endAt = when {
            startAt > 0 -> startAt + minutes
            remaining != null -> now() + remaining * 1000
            prev.phase == Phase.Running -> prev.endAt
            else -> now() + minutes
        }
        return Snapshot(Phase.Running, key, endAt = endAt, progress = if (delayed) 0 else progress, startAt = startAt)
    }

    /** Starts tonight's programme. Returns what happened, ready to show. */
    fun start(): Snapshot {
        val key = store.program
        val snap = guard {
            if (store.haId == null && !findDishwasher()) return@guard noDishwasher()
            val appliance = api.get(ha).getJSONObject("data")
            if (!appliance.optBoolean("connected", true)) return@guard offline()

            val status = statusMap()
            val door = status["BSH.Common.Status.DoorState"]?.toString()?.substringAfterLast('.')
            if (door == "Open") return@guard doorOpen()
            if (status["BSH.Common.Status.RemoteControlStartAllowed"] == false) return@guard remoteOff()

            // Wake it up if it has switched itself off. Not every model needs or allows this.
            try {
                api.put("$ha/settings/BSH.Common.Setting.PowerState", JSONObject().put("data",
                    JSONObject().put("key", "BSH.Common.Setting.PowerState").put("value", "BSH.Common.EnumType.PowerState.On")))
                Thread.sleep(1500)
            } catch (_: HcError) { }

            // Before 23:30 the dishwasher waits for cheap energy; inside the window it starts now.
            // Only the default Eco 50 waits; a one-off pick from the cog starts now.
            val delay = if (key == Programs.ECO50) CheapEnergy.delaySeconds() else 0
            val options = JSONArray()
            if (delay > 0) options.put(JSONObject().put("key", "BSH.Common.Option.StartInRelative").put("value", delay).put("unit", "seconds"))
            api.put("$ha/programs/active", JSONObject().put("data",
                JSONObject().put("key", key).put("options", options)))
            store.tonight = null
            store.emptied = false
            val startAt = if (delay > 0) now() + delay * 1000 else 0
            Snapshot(Phase.Running, key, endAt = (if (startAt > 0) startAt else now()) + (store.minutes(key) ?: 120) * 60_000L, startAt = startAt)
        }
        val result = if (snap.phase == Phase.Blocked) snap.copy(retryStart = true) else snap
        store.snapshot = result
        return result
    }

    fun stop(): Snapshot {
        guard { api.delete("$ha/programs/active"); Snapshot(Phase.Idle) }
        Thread.sleep(1500)
        return refresh()
    }

    /** Programmes this dishwasher offers, Eco 50 first. */
    fun programs(): List<String> = try {
        val arr = api.get("$ha/programs/available").getJSONObject("data").getJSONArray("programs")
        val keys = (0 until arr.length()).map { arr.getJSONObject(it).getString("key") }
        listOf(Programs.ECO50) + keys.filter { it != Programs.ECO50 }
    } catch (_: Exception) { listOf(Programs.ECO50) }

    // --- helpers ---

    private fun statusMap(): Map<String, Any?> {
        val arr = api.get("$ha/status").getJSONObject("data").getJSONArray("status")
        return (0 until arr.length()).associate { arr.getJSONObject(it).let { s -> s.getString("key") to s.opt("value") } }
    }

    private fun options(arr: JSONArray?): Map<String, Any?> {
        if (arr == null) return emptyMap()
        return (0 until arr.length()).associate { arr.getJSONObject(it).let { o -> o.getString("key") to o.opt("value") } }
    }

    private inline fun guard(block: () -> Snapshot): Snapshot = try {
        block()
    } catch (_: SignedOut) {
        Snapshot(Phase.Unlinked)
    } catch (e: HcError) {
        fromError(e)
    } catch (e: Exception) {
        if (HomeConnect.isNetwork(e)) Snapshot(Phase.Blocked, head = "No connection. Check your phone is online.")
        else Snapshot(Phase.Blocked, head = "Something went wrong. Try again.")
    }

    private fun fromError(e: HcError): Snapshot {
        val k = e.key.lowercase()
        return when {
            "door" in k -> doorOpen()
            "remotestart" in k || "remotecontrol" in k -> remoteOff()
            "connection" in k || "offline" in k || "disconnected" in k -> offline()
            e.code == 429 -> Snapshot(Phase.Blocked, head = "Too many tries. Wait a minute.")
            else -> Snapshot(Phase.Blocked, head = "${store.haName} said no. ${e.message.trimEnd('.')}.")
        }
    }

    private fun doorOpen() = Snapshot(Phase.Blocked, head = "Door open. Close it, then try again.", retryStart = true)
    private fun remoteOff() = Snapshot(Phase.Blocked, head = "Remote start is off. Turn it on at ${store.haName}, then try again.", retryStart = true)
    private fun offline() = Snapshot(Phase.Blocked, head = "Can’t reach ${store.haName}. Check it is on and online.")
    private fun noDishwasher() = Snapshot(Phase.Blocked, head = "No dishwasher on this Bosch account.")
    private fun now() = System.currentTimeMillis()
}
