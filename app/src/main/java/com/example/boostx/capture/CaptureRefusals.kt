package com.example.boostx.capture

/**
 * What the silence watchdog has learned during one capture session: which sessions, and then
 * which apps, play into a silent capture and must be left alone.
 *
 * The watchdog used to answer that by ending the whole session — every app back to unprocessed
 * because one of them could not be captured. Now only the offenders are released, and
 * processing carries on for everything else.
 *
 * A first offence releases just that session. Sessions churn — a new one per track, per seek —
 * so an app that truly forbids capture comes straight back on a fresh id; a second offence
 * therefore leaves the whole app unmuted for the rest of the session. An app that merely played
 * a stretch of genuine digital silence once loses nothing beyond that one session.
 *
 * Pure, so the escalation can be tested without a device.
 */
internal class CaptureRefusals(private val strikesPerPackage: Int = DEFAULT_STRIKES) {

    companion object {
        const val DEFAULT_STRIKES = 2
    }

    private val sessions = HashSet<Int>()
    private val packages = LinkedHashSet<String>()
    private val strikes = HashMap<String, Int>()

    /** Apps left unprocessed for the rest of this capture session, in the order they were caught. */
    val refusedPackages: Set<String> get() = packages

    fun isRefused(session: SessionScanner.Session): Boolean =
        session.sessionId in sessions || session.packageName in packages

    /**
     * Records that [offenders] played into a silent capture. Returns the apps that this pushed
     * over the limit and are now refused outright.
     */
    fun record(offenders: Collection<SessionScanner.Session>): Set<String> {
        val newlyRefused = LinkedHashSet<String>()
        for (offender in offenders) {
            sessions += offender.sessionId
            val count = (strikes[offender.packageName] ?: 0) + 1
            strikes[offender.packageName] = count
            if (count >= strikesPerPackage && packages.add(offender.packageName)) {
                newlyRefused += offender.packageName
            }
        }
        return newlyRefused
    }

    fun reset() {
        sessions.clear()
        packages.clear()
        strikes.clear()
    }
}
