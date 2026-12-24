package nl.neverhealth.loop

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Which days a band read covers, and when a run reads the band at all. Pure functions, so the unit tests run
 * them on the laptop. The goals: no lost day, and few and short connections, because each connection costs
 * battery on the band and on the phone (docs/phone-app.md, "Sync times").
 */
object ReadPlan {
    /** A day is final after a read without errors that started at least this long after the end of the day. */
    const val FINAL_AFTER_HOURS = 6L

    /** An empty local copy (first start, new install) reads this far back. Nothing deletes data from the band. */
    const val FIRST_READ_DAYS = 30L

    /** After a long gap, a read goes at most this far back. */
    const val MAX_READ_DAYS = 60L

    /**
     * For each call of the 24/7 heart rate and PPI, the SDK downloads all 24/7 files of the band and keeps only
     * the asked dates. Thus one call covers some days. Not more: the PPI of one day is 13 to 17 MB as JSON.
     */
    const val CHUNK_DAYS = 4L

    /** The first day to read. [lastComplete]: the start of the last read without errors. */
    fun from(lastComplete: LocalDateTime?, now: LocalDateTime, localEmpty: Boolean): LocalDate {
        val today = now.toLocalDate()
        if (localEmpty || lastComplete == null) return today.minusDays(FIRST_READ_DAYS)
        val open = lastComplete.minusHours(FINAL_AFTER_HOURS).toLocalDate()
        val oldest = today.minusDays(MAX_READ_DAYS)
        return when {
            open.isBefore(oldest) -> oldest
            open.isAfter(today) -> today
            else -> open
        }
    }

    /** [from]..[to] in parts of at most [CHUNK_DAYS] days, oldest first. */
    fun chunks(from: LocalDate, to: LocalDate): List<Pair<LocalDate, LocalDate>> {
        val out = mutableListOf<Pair<LocalDate, LocalDate>>()
        var start = from
        while (!start.isAfter(to)) {
            val end = start.plusDays(CHUNK_DAYS - 1).let { if (it.isAfter(to)) to else it }
            out += start to end
            start = end.plusDays(1)
        }
        return out
    }

    /** A good read is younger than [gapMin] minutes: this run does not read the band again. */
    fun recentEnough(lastRead: Instant?, now: Instant, gapMin: Long): Boolean =
        gapMin > 0 && lastRead != null && Duration.between(lastRead, now).toMinutes() < gapMin
}

/**
 * The presence events of the companion device. The Loop sends its advertisements with gaps. Thus, while it is
 * near, Android reports "disappeared" and "appeared" approximately every 10 seconds (SDK log). Only a
 * return after a real absence counts.
 */
object Presence {
    /** An absence of at least this long is real. */
    const val AWAY_MIN = 10L

    /** Minimum time between the start of a read and a read that a return starts. */
    const val GAP_MIN = 30L

    /**
     * The periodic job trusts "away" for at most this long. Then it tries the band again, also when Android
     * stopped sending presence events.
     */
    const val TRUST_AWAY_HOURS = 12L

    /** The band disappeared at least [AWAY_MIN] minutes ago, and did not appear again since then. */
    fun away(appeared: Instant?, disappeared: Instant?, now: Instant): Boolean =
        absent(appeared, disappeared) && Duration.between(disappeared, now).toMinutes() >= AWAY_MIN

    /** An "appeared" event starts a read: the band comes back, and no read started in the last [GAP_MIN] minutes. */
    fun readOnReturn(appeared: Instant?, disappeared: Instant?, lastAttempt: Instant?, now: Instant): Boolean =
        away(appeared, disappeared, now) && (lastAttempt == null || Duration.between(lastAttempt, now).toMinutes() >= GAP_MIN)

    /** The periodic job leaves the band alone: it is away, and its return starts the read. */
    fun skipWhileAway(appeared: Instant?, disappeared: Instant?, now: Instant): Boolean =
        away(appeared, disappeared, now) && Duration.between(disappeared, now).toHours() < TRUST_AWAY_HOURS

    /** The time to keep at a "disappeared" event: the first event of an absence counts. */
    fun disappearedAt(appeared: Instant?, disappeared: Instant?, now: Instant): Instant =
        if (absent(appeared, disappeared)) disappeared!! else now

    private fun absent(appeared: Instant?, disappeared: Instant?): Boolean =
        disappeared != null && (appeared == null || disappeared.isAfter(appeared))
}

/**
 * The band writes the sleep file of a night some time after the wake-up: between some seconds and
 * one hour after it. A read before that time gets no night, and the screen has no Sleep. Then the
 * app reads the band again every [RETRY_MIN] minutes until the night is in, for at most [WAIT_HOURS] hours
 * after the wake-up (docs/phone-app.md, "Sync times").
 */
object NightWait {
    const val RETRY_MIN = 30L

    /** After this time without a sleep file, the band does not make one for this night. */
    const val WAIT_HOURS = 3L

    /** Less sleep than this since midnight is a nap or a wake-up early in the night, not the end of a night. */
    const val MIN_SLEEP_MIN = 60L

    /**
     * A shorter sleep span does not count. The band can mark approximately the first 6 minutes of a new block
     * of activity samples as sleep, and a read can start a new block (docs/phone-app.md, "The cost
     * of a sync for the activity data"). Without this limit, each read would move the wake-up.
     */
    const val MIN_SPAN_MIN = 10L

    /**
     * The wake-up after a night that the band did not give yet, or null. [activity]: the activity classes of
     * today from the band, [hasNight]: the local copy has the sleep file of today.
     */
    fun wake(activity: List<Span<Activity>>, hasNight: Boolean): LocalDateTime? {
        if (hasNight) return null
        fun minutes(s: Span<Activity>) = Duration.between(s.start, s.end).toMinutes()
        val last = activity.maxByOrNull { it.end } ?: return null
        val sleep = activity.filter { it.value == Activity.SLEEP && minutes(it) >= MIN_SPAN_MIN }
        // Still asleep: the band makes the file after the wake-up.
        if (last.value == Activity.SLEEP && minutes(last) >= MIN_SPAN_MIN) return null
        if (sleep.sumOf(::minutes) < MIN_SLEEP_MIN) return null
        return sleep.maxOf { it.end }
    }

    /** The time of the next read for the night, or null: there is no night to wait for, or the wait is over. */
    fun next(wake: LocalDateTime?, now: LocalDateTime): LocalDateTime? {
        wake ?: return null
        return now.plusMinutes(RETRY_MIN).takeIf { !it.isAfter(wake.plusHours(WAIT_HOURS)) }
    }
}
