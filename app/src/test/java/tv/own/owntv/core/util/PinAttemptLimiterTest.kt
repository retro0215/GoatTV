package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-043: wrong PIN guesses are limited at the verification layer — 4 free, then 30 s, 1 min, 2 min and
 * 5 min (the cap). Never a permanent lock; nothing about a cooldown resets when a dialog or the app is
 * reopened; the PIN itself is never stored.
 */
class PinAttemptLimiterTest {

    private class MemoryStore : PinAttemptLimiter.Store {
        val entries = mutableMapOf<String, PinAttemptLimiter.Entry>()
        override fun read(key: String) = entries[key]
        override fun write(key: String, entry: PinAttemptLimiter.Entry?) { if (entry == null) entries.remove(key) else entries[key] = entry }
    }

    private val store = MemoryStore()
    private var now = 1_000_000_000L
    private val limiter = PinAttemptLimiter(store) { now }
    private val key = PinAttemptLimiter.profileKey(7)
    private val hash = Pin.hash("2468")
    private var checks = 0

    private fun attempt(pin: String, l: PinAttemptLimiter = limiter) = l.verify(key, pin) { checks++; Pin.verify(it, hash) }

    private fun fail(times: Int) = repeat(times) { attempt("0000") }

    @Test fun `the right PIN is accepted and leaves no record`() {
        assertEquals(PinAttemptLimiter.Result.Accepted, attempt("2468"))
        assertTrue(store.entries.isEmpty())
    }

    @Test fun `four wrong PINs cost nothing, the fifth starts a 30 second cooldown`() {
        repeat(4) { assertEquals(PinAttemptLimiter.Result.Rejected(0L), attempt("0000")) }
        assertEquals(PinAttemptLimiter.Result.Rejected(30_000L), attempt("0000"))
        assertEquals(30_000L, limiter.remainingCooldownMs(key))
    }

    @Test fun `during a cooldown even the right PIN is not checked`() {
        fail(5)
        val before = checks
        now += 10_000L
        assertEquals(PinAttemptLimiter.Result.CoolingDown(20_000L), attempt("2468"))
        assertEquals("the PIN is not evaluated while cooling down", before, checks)
    }

    @Test fun `the cooldown expires, then the right PIN works and clears the record`() {
        fail(5)
        now += 30_000L
        assertEquals(0L, limiter.remainingCooldownMs(key))
        assertEquals(PinAttemptLimiter.Result.Accepted, attempt("2468"))
        assertTrue(store.entries.isEmpty())
        // A fresh start: the next mistake is free again.
        assertEquals(PinAttemptLimiter.Result.Rejected(0L), attempt("0000"))
    }

    @Test fun `cooldowns grow 30 s, 1 min, 2 min, then stay at 5 min`() {
        fail(4)
        val waits = (1..5).map {
            val r = attempt("0000") as PinAttemptLimiter.Result.Rejected
            now += r.cooldownMs
            r.cooldownMs
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 300_000L, 300_000L), waits)
    }

    @Test fun `closing and reopening the prompt, or restarting the app, keeps the cooldown`() {
        fail(5)
        // A new limiter over the same persisted store = a reopened dialog, another screen or a restart.
        val reopened = PinAttemptLimiter(store) { now }
        assertEquals(30_000L, reopened.remainingCooldownMs(key))
        assertTrue(attempt("2468", reopened) is PinAttemptLimiter.Result.CoolingDown)
    }

    @Test fun `each lock keeps its own record`() {
        fail(5)
        val other = PinAttemptLimiter.profileKey(8)
        val customize = PinAttemptLimiter.customizeKey(7)
        assertEquals(0L, limiter.remainingCooldownMs(other))
        assertEquals(0L, limiter.remainingCooldownMs(customize))
        assertEquals(PinAttemptLimiter.Result.Accepted, limiter.verify(customize, "1357") { it == "1357" })
    }

    @Test fun `an hour without a wrong PIN forgets earlier mistakes`() {
        fail(4)
        now += PinAttemptLimiter.FORGET_AFTER_MS
        assertEquals(PinAttemptLimiter.Result.Rejected(0L), attempt("0000"))
        assertEquals(1, store.entries.getValue(key).failures)
    }

    @Test fun `a clock moved back never makes the wait longer than 5 minutes`() {
        fail(5)
        now -= 7 * 24 * 60 * 60_000L // a week back
        assertEquals(PinAttemptLimiter.MAX_COOLDOWN_MS, limiter.remainingCooldownMs(key))
        now += PinAttemptLimiter.MAX_COOLDOWN_MS
        assertEquals(0L, limiter.remainingCooldownMs(key))
        assertEquals(PinAttemptLimiter.Result.Accepted, attempt("2468"))
    }

    @Test fun `a lock with no PIN is always open and never counted`() {
        repeat(10) { assertEquals(PinAttemptLimiter.Result.Accepted, limiter.verify(key, "0000") { Pin.verify(it, null) }) }
        assertNull(store.entries[key])
    }

    @Test fun `the record holds counts and times only, never the PIN`() {
        fail(5)
        // The stored record has exactly these three numbers and no other field (see Entry).
        assertEquals(PinAttemptLimiter.Entry(failures = 5, lastFailureAtMs = now, lockedUntilMs = now + 30_000L), store.entries.getValue(key))
        assertEquals(listOf(key), store.entries.keys.toList())
    }
}
