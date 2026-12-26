package app.family.igguard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The child's private time (the 15-minute code or the 3-minute parent password): nothing from messages is read, stored, analysed or
 * sent, and what was written during it is not collected afterwards either. Whether one is running is decided by
 * [GuardEngine.isTemporarilyUnlocked]; this keeps when they were, so that later readers can leave those messages out.
 */
internal object PrivateTime {
    private const val LOG = "private_times_json"
    private const val COUNT = "private_time_count"
    /** Longer than any reader looks back (an Instagram export: [RiskLimits.DAYS]). */
    private const val KEEP_MS = (RiskLimits.DAYS + 1) * 86_400_000L
    /** Instagram's times and this phone's clock may differ a little, so a minute on both sides counts as private too. */
    const val MARGIN_MS = 60_000L

    /** The clock the stored times were written by: its distance from the monotonic clock, and the start of the phone that one counts from. */
    private const val CLOCK = "private_times_clock_ms"; private const val SEEN = "private_times_clock_rt"; private const val BOOT = "private_times_boot"

    /** How many private times this phone has had. Screen readers compare it: messages on screen carry no time of their own. */
    fun count(ctx: Context): Int = LocalVault.preferences(ctx).getInt(COUNT, 0)

    fun started(ctx: Context, durationMs: Long): Unit = synchronized(this) {
        val wall = GuardEngine.wallClock(); val old = times(ctx); val kept = JSONArray()
        // One that still runs ends here: the new one decides from now on, also when it is shorter.
        for (i in 0 until old.length()) old.getJSONObject(i).let { if (it.getLong("end") > wall - KEEP_MS) kept.put(it.put("end", minOf(it.getLong("end"), wall))) }
        check(store(ctx, kept.put(JSONObject().put("start", wall).put("end", wall + durationMs)), count(ctx) + 1))
    }

    /** The running private time is over now: by hand, by its clock, or because the phone restarted. */
    fun ended(ctx: Context): Unit = synchronized(this) {
        val all = times(ctx); val last = all.optJSONObject(all.length() - 1) ?: return
        val wall = GuardEngine.wallClock()
        if (last.getLong("end") > wall) store(ctx, all.apply { last.put("end", wall) }, count(ctx))
    }

    /** Moves the stored times with a wall clock that was changed. Called often, so that a restart finds them in the clock of that moment. */
    fun followClock(ctx: Context) { times(ctx) }

    private fun store(ctx: Context, all: JSONArray, count: Int): Boolean {
        val now = GuardEngine.monotonicClock()
        return LocalVault.preferences(ctx).edit().putString(LOG, all.toString()).putInt(COUNT, count)
            .putLong(CLOCK, GuardEngine.wallClock() - now).putLong(SEEN, now).putString(BOOT, GuardEngine.bootMarker(ctx)).commit()
    }

    /** The stored times in today's clock. */
    private fun times(ctx: Context): JSONArray = synchronized(this) {
        val p = LocalVault.preferences(ctx)
        val all = try { JSONArray(p.getString(LOG, "[]")) } catch (_: Exception) { JSONArray() }
        if (all.length() == 0) return all
        val now = GuardEngine.monotonicClock(); val clock = GuardEngine.wallClock() - now; val moved = clock - p.getLong(CLOCK, clock)
        val restarted = p.getString(BOOT, "") != GuardEngine.bootMarker(ctx) || now < p.getLong(SEEN, 0L)
        if (!restarted && kotlin.math.abs(moved) < 1_000L) return all
        for (i in 0 until all.length()) {
            val it = all.getJSONObject(i); val start = it.getLong("start"); val end = it.getLong("end")
            if (!restarted) it.put("start", start + moved).put("end", end + moved)
            // [clock] is now the moment of the restart: none ended later. One that seems to start later was written before the clock was set back unseen: its whole length counts up to the restart.
            else if (end > clock) it.put("start", if (start < clock) start else clock - (end - start)).put("end", clock)
        }
        store(ctx, all, count(ctx)); all
    }

    fun ranges(ctx: Context): List<LongRange> {
        val all = times(ctx)
        return (0 until all.length()).map { all.getJSONObject(it) }.map { it.getLong("start") - MARGIN_MS..it.getLong("end") + MARGIN_MS }
    }
    /** Was a message with this time written during a private time? */
    fun covers(ctx: Context, timeMs: Long): Boolean = ranges(ctx).any { timeMs in it }
}
