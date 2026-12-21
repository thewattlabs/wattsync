package wattsync.core.state

/**
 * Where a pair remembers how far it has read a [wattsync.core.spi.ChangeFeed].
 *
 * The cursor is per pair and per side, not per backend: two pairs can point at the same account, and a
 * cursor means "everything up to here has been applied *for this pair*". Storing one cursor per backend
 * would let the pair that ran second think the changes that arrived between the two runs were its own.
 *
 * Keeping the cursor is what makes a run incremental at all: without one there is nothing to ask the feed
 * for, and the engines fall back to a scan, which is exactly what they do today.
 */
interface ChangeCursorStore {

    suspend fun cursor(pairId: String, side: PairSide): String?

    suspend fun put(pairId: String, side: PairSide, cursor: String)

    /** Forgets one cursor, so the next run scans instead of trusting a token the service may have dropped. */
    suspend fun forget(pairId: String, side: PairSide)

    /** Forgets both cursors of [pairId]; every other pair is untouched. */
    suspend fun forgetPair(pairId: String)
}

/** Which end of a pair a cursor belongs to. */
enum class PairSide {
    SOURCE,
    TARGET,
}

class InMemoryChangeCursorStore : ChangeCursorStore {

    private val cursors = mutableMapOf<Pair<String, PairSide>, String>()

    override suspend fun cursor(pairId: String, side: PairSide): String? = cursors[pairId to side]

    override suspend fun put(pairId: String, side: PairSide, cursor: String) {
        cursors[pairId to side] = cursor
    }

    override suspend fun forget(pairId: String, side: PairSide) {
        cursors.remove(pairId to side)
    }

    override suspend fun forgetPair(pairId: String) {
        cursors.keys.removeAll { it.first == pairId }
    }
}
