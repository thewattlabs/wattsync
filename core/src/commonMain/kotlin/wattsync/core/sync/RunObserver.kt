package wattsync.core.sync

/**
 * What a run is working on right now, as one callback.
 *
 * A run writes a log entry when a file is *done*, so the only thing a screen can show from the log is the last finished
 * file. That is the wrong file during the interesting case: one that takes minutes. The engines know the answer before
 * they start — they have the path and, usually, the size — so this is where they say it.
 *
 * A callback promises exactly two things: it is called once per file, and it is called before any bytes move for that
 * file. It says nothing about progress *inside* one file, because a transfer and a `FULL` check hold the file in memory
 * whole (`SPECS.md` §13) and there is nothing in between to report.
 *
 * It is called from whatever thread the run is on, so an implementation must be cheap and must not throw: it is a
 * report, not a step the run can fail.
 */
fun interface RunObserver {

    fun onFileStarted(path: String, sizeBytes: Long?)

    companion object {
        /** The observer of a run nobody is watching, which is every test and every headless caller. */
        val None: RunObserver = RunObserver { _, _ -> }
    }
}
