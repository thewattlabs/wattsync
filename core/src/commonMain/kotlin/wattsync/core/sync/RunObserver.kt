package wattsync.core.sync

/**
 * What a run is working on right now, as one callback.
 *
 * A run writes a log entry when a file is *done*, so the only thing a screen can show from the log is the last finished
 * file. That is the wrong file during the interesting case: one that takes minutes. The engines know the answer before
 * they start — they have the path and, usually, the size — so this is where they say it.
 *
 * A run promises two things. It calls [onFileStarted] once per file, before any bytes move for it. It calls [onBytes]
 * as the file goes past, which is only possible because a streamed copy never holds the file: a whole-file read has
 * nothing to say between "starting" and "finished", and a backend that declines streaming simply reports nothing.
 *
 * Both are called from whatever thread the run is on, so an implementation must be cheap and must not throw: they are
 * reports, not steps the run can fail.
 */
interface RunObserver {

    fun onFileStarted(path: String, sizeBytes: Long?)

    /**
     * How far the file in flight has got.
     *
     * [readBytes] is the running total for this file; [totalBytes] is what the run knows the file's size to be, and is
     * `null` when it does not know — a provider that lists without sizes, or a source whose stream ends when it ends.
     */
    fun onBytes(path: String, readBytes: Long, totalBytes: Long?) {}

    companion object {
        /** The observer of a run nobody is watching, which is every test and every headless caller. */
        val None: RunObserver = object : RunObserver {
            override fun onFileStarted(path: String, sizeBytes: Long?) = Unit
        }
    }
}
