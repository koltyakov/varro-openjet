package varro.store

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.Json

class SessionReadStoreTest {
    @Test fun `reads only move forward and report what changed`() {
        val store = SessionReadStore()
        assertEquals(mapOf("ses_a" to 10L), store.merge(mapOf("ses_a" to 10L)))
        assertEquals(emptyMap<String, Long>(), store.merge(mapOf("ses_a" to 9L)))
        assertEquals(emptyMap<String, Long>(), store.merge(mapOf("ses_a" to 10L)))
        assertEquals(mapOf("ses_a" to 11L), store.merge(mapOf("ses_a" to 11L, "bad/id" to 12L, "ses_b" to -1L)))
        assertEquals(11L, store.seenAt("ses_a"))
        assertNull(store.seenAt("ses_b"))
    }

    @Test fun `persisted state round trips and drops malformed entries`() {
        val store = SessionReadStore()
        store.loadState(SessionReadStore.StoreState().apply {
            reads = """{"ses_a":10,"ses_b":"11","ses_c":-1,"ses_d":12.2,"bad id":13,"ses_e":null}"""
        })
        assertEquals(mapOf("ses_a" to 10L, "ses_d" to 13L), store.list())
        val restored = SessionReadStore()
        restored.loadState(SessionReadStore.StoreState().apply { reads = store.state.reads })
        assertEquals(store.list(), restored.list())
        val corrupt = SessionReadStore()
        corrupt.loadState(SessionReadStore.StoreState().apply { reads = "not json" })
        assertTrue(corrupt.list().isEmpty())
    }

    @Test fun `timestamps must be finite non-negative numbers`() {
        assertEquals(5L, SessionReadStore.timestamp(Json.toElement(5)))
        assertEquals(6L, SessionReadStore.timestamp(Json.toElement(5.1)))
        for (value in listOf(Json.toElement(-1), Json.toElement("5"), Json.toElement(Double.NaN), Json.toElement(Double.POSITIVE_INFINITY), null)) {
            assertNull(SessionReadStore.timestamp(value))
        }
    }

    @Test fun `the oldest reads are pruned beyond the bound`() {
        val store = SessionReadStore()
        store.merge((0 until SessionReadStore.MAX_ENTRIES + 2).associate { "ses_$it" to it.toLong() })
        assertEquals(SessionReadStore.MAX_ENTRIES, store.list().size)
        assertNull(store.seenAt("ses_0"))
        assertNull(store.seenAt("ses_1"))
        assertEquals(2L, store.seenAt("ses_2"))
    }
}
