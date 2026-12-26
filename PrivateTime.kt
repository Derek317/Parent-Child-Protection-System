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

    private fun log(ctx: Context) = try { JSONArray(LocalVault.preferences(ctx).getString(LOG, "[]")) } catch (_: Exception) { JSONArray() }

    /** How many private times this phone has had. Screen readers compare it: messages on screen carry no time of their own. */
    fun count(ctx: Context): Int = LocalVault.preferences(ctx).getInt(COUNT, 0)

    fun started(ctx: Context, durationMs: Long) {
        val wall = GuardEngine.wallClock(); val now = GuardEngine.monotonicClock()
        val kept = JSONArray(); val old = log(ctx)
        for (i in maxOf(0, old.length() - 63) until old.length()) old.getJSONObject(i).let { if (it.getLong("end") > wall - KEEP_MS) kept.put(it) }
        kept.put(JSONObject().put("start", wall).put("end", wall + durationMs).put("start_rt", now).put("end_rt", now + durationMs).put("boot", GuardEngine.bootMarker(ctx)))
        check(LocalVault.preferences(ctx).edit().putString(LOG, kept.toString()).putInt(COUNT, count(ctx) + 1).commit())
    }

    /** The running private time is over now: by hand, by its clock, or because the phone restarted. */
    fun ended(ctx: Context) {
        val all = log(ctx); val last = all.optJSONObject(all.length() - 1) ?: return
        val wall = GuardEngine.wallClock(); val now = GuardEngine.monotonicClock()
        if (sameBoot(ctx, last, now)) { if (last.getLong("end_rt") > now) last.put("end_rt", now) }
        last.put("end", range(ctx, last, wall, now).last)
        LocalVault.preferences(ctx).edit().putString(LOG, all.toString()).commit()
    }

    private fun sameBoot(ctx: Context, entry: JSONObject, now: Long) = entry.getString("boot") == GuardEngine.bootMarker(ctx) && now >= entry.getLong("start_rt")
    /** In today's clock: a wall clock that was changed meanwhile moves the times with it. After a restart it cannot have ended later than the restart. */
    private fun range(ctx: Context, entry: JSONObject, wall: Long, now: Long): LongRange =
        if (sameBoot(ctx, entry, now)) wall - (now - entry.getLong("start_rt"))..wall - (now - entry.getLong("end_rt"))
        else minOf(entry.getLong("end"), wall - now).let { minOf(entry.getLong("start"), it)..it }

    fun ranges(ctx: Context): List<LongRange> {
        val all = log(ctx); val wall = GuardEngine.wallClock(); val now = GuardEngine.monotonicClock()
        return (0 until all.length()).map { range(ctx, all.getJSONObject(it), wall, now) }.map { it.first - MARGIN_MS..it.last + MARGIN_MS }
    }
    /** Was a message with this time written during a private time? */
    fun covers(ctx: Context, timeMs: Long): Boolean = ranges(ctx).any { timeMs in it }
}
