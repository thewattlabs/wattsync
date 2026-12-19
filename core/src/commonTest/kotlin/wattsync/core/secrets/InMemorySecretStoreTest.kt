package wattsync.core.secrets

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InMemorySecretStoreTest {

    @Test
    fun putGetRemove() = runTest {
        val store = InMemorySecretStore()
        assertNull(store.get("k"))
        store.put("k", "secret-value")
        assertEquals("secret-value", store.get("k"))
        store.remove("k")
        assertNull(store.get("k"))
    }
}
