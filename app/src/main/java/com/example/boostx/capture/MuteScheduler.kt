package com.example.boostx.capture

/**
 * Decides which sessions to mute and which to let go, given what the latest scan found.
 *
 * Split out from [SessionMuter] because the decision is the part worth testing and the part
 * that got the field data wrong. Attaching an `AudioEffect` needs a device; deciding *when* to
 * attach one does not.
 *
 * **Why releasing is delayed.** Audio sessions churn far harder than the naive picture
 * suggests: a minute of ordinary use on a Galaxy S21 turned over six distinct session ids while
 * the phone was close to idle. Every seek, every track change, every notification mints a new
 * one, and a session can drop out of a single dump and come straight back. Releasing on the
 * first absence therefore means unmuting an app that is still playing and re-muting it a scan
 * later — which the user hears as a burst of raw, unprocessed audio at exactly the moments
 * they are most likely to be paying attention.
 *
 * So a session has to be missing from [graceScans] consecutive scans before its mute is
 * dropped. The cost of holding one too long is nothing: the effect sits on a session that is
 * not producing audio.
 */
internal class MuteScheduler(private val graceScans: Int = DEFAULT_GRACE_SCANS) {

    companion object {
        /**
         * Three scans at one second each. Long enough to ride out the gap between two tracks,
         * short enough that a genuinely finished session is released promptly.
         */
        const val DEFAULT_GRACE_SCANS = 3
    }

    /** Consecutive scans each currently-muted session has been absent for. */
    private val missingFor = HashMap<Int, Int>()

    data class Plan(
        /** Sessions to attach a mute to now. */
        val attach: List<Int>,
        /** Sessions whose mute has waited out the grace period and can be released. */
        val release: List<Int>
    )

    /**
     * @param present session ids the latest scan found *and* considered eligible to mute.
     * @param muted session ids currently held.
     */
    fun plan(present: Set<Int>, muted: Set<Int>): Plan {
        val attach = present.filter { it !in muted }

        // A session that reappeared has served no time; forget that it was ever away.
        for (sessionId in present) missingFor.remove(sessionId)

        val release = ArrayList<Int>()
        for (sessionId in muted) {
            if (sessionId in present) continue
            val misses = (missingFor[sessionId] ?: 0) + 1
            if (misses >= graceScans) {
                release += sessionId
                missingFor.remove(sessionId)
            } else {
                missingFor[sessionId] = misses
            }
        }

        // Anything no longer held is no longer our business to count.
        missingFor.keys.retainAll(muted)

        return Plan(attach, release)
    }

    fun reset() = missingFor.clear()
}
