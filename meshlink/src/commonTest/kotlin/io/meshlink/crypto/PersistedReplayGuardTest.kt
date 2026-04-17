package io.meshlink.crypto

import io.meshlink.crypto.PersistedReplayGuard.Companion.fromBytesBigEndian
import io.meshlink.crypto.PersistedReplayGuard.Companion.toBytesBigEndian
import io.meshlink.storage.InMemorySecureStorage
import kotlin.test.*

class PersistedReplayGuardTest {

    private lateinit var storage: InMemorySecureStorage

    @BeforeTest
    fun setUp() {
        storage = InMemorySecureStorage()
    }

    // ── outbound persistence ────────────────────────────────────────────

    @Test
    fun advancePersistsOutboundCounter() {
        val guard = PersistedReplayGuard("aabb", storage)
        val c1 = guard.advance()
        assertEquals(1uL, c1)

        val persisted = storage.get("replay_out_aabb")
        assertNotNull(persisted)
        assertEquals(1uL, persisted.fromBytesBigEndian())
    }

    @Test
    fun outboundCounterSurvivesRestart() {
        val g1 = PersistedReplayGuard("aabb", storage)
        g1.advance() // 1
        g1.advance() // 2
        g1.advance() // 3

        // Simulate restart
        val g2 = PersistedReplayGuard("aabb", storage)
        assertEquals(4uL, g2.advance())
    }

    // ── inbound persistence ─────────────────────────────────────────────

    @Test
    fun inboundCounterPersistedOnFlush() {
        val guard = PersistedReplayGuard("cc", storage)
        assertTrue(guard.check(5uL))
        guard.flush()

        val persisted = storage.get("replay_in_cc")
        assertNotNull(persisted)
        assertEquals(5uL, persisted.fromBytesBigEndian())
    }

    @Test
    fun inboundHighestSeenSurvivesRestart() {
        val g1 = PersistedReplayGuard("dd", storage)
        assertTrue(g1.check(10uL))
        g1.flush()

        // Simulate restart
        val g2 = PersistedReplayGuard("dd", storage)
        assertFalse(g2.check(10uL), "counter at highestSeen must be rejected after restart")
        assertFalse(g2.check(5uL), "counter below highestSeen must be rejected after restart")
        assertTrue(g2.check(11uL), "counter above highestSeen must be accepted")
    }

    @Test
    fun inboundPersistedOnEveryHighWaterMarkAdvance() {
        val guard = PersistedReplayGuard("ee", storage)
        assertTrue(guard.check(1uL))
        assertEquals(1uL, storage.get("replay_in_ee")!!.fromBytesBigEndian(), "should persist on first advance")

        assertTrue(guard.check(2uL))
        assertEquals(2uL, storage.get("replay_in_ee")!!.fromBytesBigEndian(), "should persist on second advance")

        assertTrue(guard.check(3uL))
        assertEquals(3uL, storage.get("replay_in_ee")!!.fromBytesBigEndian(), "should persist on third advance")
    }

    @Test
    fun windowFillDoesNotPersistInbound() {
        val guard = PersistedReplayGuard("ff", storage)
        assertTrue(guard.check(5uL))  // high-water mark → persists
        assertEquals(5uL, storage.get("replay_in_ff")!!.fromBytesBigEndian())

        // Accepting counters within the window (below high-water mark) should NOT persist
        assertTrue(guard.check(3uL))
        assertEquals(5uL, storage.get("replay_in_ff")!!.fromBytesBigEndian(), "window fill should not re-persist")

        assertTrue(guard.check(4uL))
        assertEquals(5uL, storage.get("replay_in_ff")!!.fromBytesBigEndian(), "window fill should not re-persist")

        // New high-water mark → persists again
        assertTrue(guard.check(6uL))
        assertEquals(6uL, storage.get("replay_in_ff")!!.fromBytesBigEndian(), "new high-water mark should persist")
    }

    @Test
    fun rejectedMessagesDoNotPersist() {
        val guard = PersistedReplayGuard("gg", storage)
        assertTrue(guard.check(1uL))
        assertEquals(1uL, storage.get("replay_in_gg")!!.fromBytesBigEndian())

        assertFalse(guard.check(1uL))  // duplicate
        assertFalse(guard.check(0uL))  // sentinel
        assertEquals(1uL, storage.get("replay_in_gg")!!.fromBytesBigEndian(), "rejected messages should not change persisted value")
    }

    // ── peer isolation ──────────────────────────────────────────────────

    @Test
    fun separatePeersAreIsolated() {
        val g1 = PersistedReplayGuard("aa", storage)
        val g2 = PersistedReplayGuard("bb", storage)

        g1.advance() // aa → 1
        g1.advance() // aa → 2
        g2.advance() // bb → 1

        // Simulate restart
        val g1r = PersistedReplayGuard("aa", storage)
        val g2r = PersistedReplayGuard("bb", storage)
        assertEquals(3uL, g1r.advance())
        assertEquals(2uL, g2r.advance())
    }

    // ── fresh guard ─────────────────────────────────────────────────────

    @Test
    fun freshGuardStartsAtZero() {
        val guard = PersistedReplayGuard("ff", storage)
        val snap = guard.snapshot()
        assertEquals(0uL, snap.outboundCounter)
        assertEquals(0uL, snap.highestSeen)
    }

    // ── serialisation helpers ───────────────────────────────────────────

    @Test
    fun bigEndianRoundTrip() {
        val values = listOf(0uL, 1uL, 255uL, 256uL, ULong.MAX_VALUE, 0x0102030405060708uL)
        for (v in values) {
            assertEquals(v, v.toBytesBigEndian().fromBytesBigEndian())
        }
    }

    @Test
    fun bigEndianEncodingLayout() {
        val bytes = 0x0102030405060708uL.toBytesBigEndian()
        assertEquals(8, bytes.size)
        assertEquals(0x01.toByte(), bytes[0])
        assertEquals(0x02.toByte(), bytes[1])
        assertEquals(0x07.toByte(), bytes[6])
        assertEquals(0x08.toByte(), bytes[7])
    }

    // ── error handling ──────────────────────────────────────────────────

    @Test
    fun corruptedStorageTreatedAsZero() {
        storage.put("replay_out_zz", byteArrayOf(1, 2, 3))   // wrong size
        storage.put("replay_in_zz", byteArrayOf())             // empty
        val guard = PersistedReplayGuard("zz", storage)
        assertEquals(1uL, guard.advance(), "corrupted storage should default to 0")
    }

    // ── persist-before-increment crash safety (issue #88) ───────────

    @Test
    fun persistedValueIsAlwaysAheadOfOrEqualToMemory() {
        val guard = PersistedReplayGuard("crash", storage)

        // After each advance, the persisted value must be >= the returned counter.
        // This ensures that even if a crash occurs between persist and memory
        // increment, the restarted counter will never reuse a value.
        repeat(10) {
            val counter = guard.advance()
            val persisted = storage.get("replay_out_crash")!!.fromBytesBigEndian()
            assertTrue(
                persisted >= counter,
                "Persisted value ($persisted) must be >= returned counter ($counter)"
            )
        }
    }

    @Test
    fun crashBetweenPersistAndIncrementNeverReusesCounter() {
        // Simulate: advance() persists next=1, then "crash" before memory increment.
        // On restart, the persisted value (1) is loaded. The next advance() returns 2.
        // Counter 1 was never used for a sent message (crash happened before send),
        // so the gap from 0→2 is safe.
        val g1 = PersistedReplayGuard("sim", storage)
        val c1 = g1.advance() // returns 1, persists 1
        assertEquals(1uL, c1)

        // Simulate crash right after advance() returns:
        // The storage has counter=1. If we "restart" a new guard,
        // it loads 1 from storage and the next advance returns 2 (no reuse of 1).
        val g2 = PersistedReplayGuard("sim", storage)
        val c2 = g2.advance() // returns 2 (loaded 1 from storage, increments to 2)
        assertEquals(2uL, c2)
        assertTrue(c2 > c1, "Restarted counter must never reuse a value")
    }

    @Test
    fun counterGapAfterCrashAcceptedByRecipientWindow() {
        // The recipient's 64-entry sliding window accepts gaps.
        // After a crash, the sender's counter jumps by 1 (gap). Verify the
        // recipient still accepts the post-crash counter.
        val recipientGuard = ReplayGuard()
        assertTrue(recipientGuard.check(1uL)) // pre-crash message
        // Counter 2 was "lost" in the crash gap
        assertTrue(recipientGuard.check(3uL), "Gap of 1 must be accepted by sliding window")
    }
}
