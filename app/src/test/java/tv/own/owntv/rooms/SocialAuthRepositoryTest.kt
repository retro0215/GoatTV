package tv.own.owntv.rooms

import io.github.jan.supabase.auth.user.UserInfo
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import tv.own.owntv.core.isolation.IsolatedTestBuild
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs in every variant. Customer builds sign in anonymously at most once; the isolated test APK
 * ([IsolatedTestBuild]) must refuse every call and never sign in, whatever the current user state.
 */
class SocialAuthRepositoryTest {

    private val dummyUser: UserInfo = mockk(relaxed = true)

    private fun assertRefused(result: Result<UserInfo>) {
        assertTrue(result.isFailure)
        assertEquals(IsolatedTestBuild.REFUSED, result.exceptionOrNull()?.message)
    }

    @Test
    fun `existing user results in zero sign-in calls`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = dummyUser

        val repo = SupabaseSocialAuthRepository(
            clientProvider = { mockk(relaxed = true) },
            stateProvider = { StoredSessionState.SIGNED_OUT },
            gate = SignInGate(),
            signInBlock = { signIns.incrementAndGet() },
            userProvider = { currentUserState }
        )

        val result = repo.ensureTvAuthenticated()
        if (IsolatedTestBuild.active) assertRefused(result) else assertTrue(result.isSuccess)
        assertEquals(0, signIns.get())
    }

    @Test
    fun `missing user results in exactly one sign-in call`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = null

        val repo = SupabaseSocialAuthRepository(
            clientProvider = { mockk(relaxed = true) },
            stateProvider = { StoredSessionState.SIGNED_OUT },
            gate = SignInGate(),
            signInBlock = {
                signIns.incrementAndGet()
                currentUserState = dummyUser
            },
            userProvider = { currentUserState }
        )

        val result = repo.ensureTvAuthenticated()
        if (IsolatedTestBuild.active) {
            // No backend user is ever created from the isolated build.
            assertRefused(result)
            assertEquals(0, signIns.get())
            assertNull(currentUserState)
        } else {
            assertTrue(result.isSuccess)
            assertEquals(1, signIns.get())
        }
    }

    @Test
    fun `five simultaneous ensureTvAuthenticated calls execute exactly ONE signInAnonymously call`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = null

        val repo = SupabaseSocialAuthRepository(
            clientProvider = { mockk(relaxed = true) },
            stateProvider = { StoredSessionState.SIGNED_OUT },
            gate = SignInGate(),
            signInBlock = {
                kotlinx.coroutines.delay(100) // simulate network latency
                signIns.incrementAndGet()
                currentUserState = dummyUser
            },
            userProvider = { currentUserState }
        )

        val deferreds = (1..5).map {
            async(Dispatchers.Default) {
                repo.ensureTvAuthenticated()
            }
        }
        val results = deferreds.awaitAll()

        if (IsolatedTestBuild.active) {
            results.forEach(::assertRefused)
            assertEquals(0, signIns.get())
        } else {
            for (res in results) {
                assertTrue(res.isSuccess)
            }
            assertEquals(1, signIns.get())
        }
    }

    // 4.6.7: the Supabase client is no longer created at app start (the channel uploader was removed), so
    // Rooms / Connect Phone are often the first to create it, while the saved session is still loading.
    @Test
    fun `saved session that loads after the client is created is reused, not replaced`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = null // storage not loaded yet

        val repo = SupabaseSocialAuthRepository(
            clientProvider = { mockk(relaxed = true) },
            stateProvider = { StoredSessionState.SIGNED_OUT },
            gate = SignInGate(),
            signInBlock = { signIns.incrementAndGet() },
            userProvider = { currentUserState },
            awaitSessionLoad = {
                kotlinx.coroutines.delay(50) // storage read finishing
                currentUserState = dummyUser
            },
        )

        val result = repo.ensureTvAuthenticated()
        if (IsolatedTestBuild.active) {
            assertRefused(result)
        } else {
            assertTrue(result.isSuccess)
            assertSame(dummyUser, result.getOrNull())
        }
        assertEquals(0, signIns.get())
    }

    @Test
    fun `failed session-load wait with nothing saved signs in exactly once`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = null

        val repo = SupabaseSocialAuthRepository(
            clientProvider = { mockk(relaxed = true) },
            stateProvider = { StoredSessionState.SIGNED_OUT },
            gate = SignInGate(),
            signInBlock = {
                signIns.incrementAndGet()
                currentUserState = dummyUser
            },
            userProvider = { currentUserState },
            awaitSessionLoad = { throw IllegalStateException("storage unavailable") },
        )

        val result = repo.ensureTvAuthenticated()
        if (IsolatedTestBuild.active) {
            assertRefused(result)
            assertEquals(0, signIns.get())
        } else {
            assertTrue(result.isSuccess)
            assertEquals(1, signIns.get())
        }
    }

    private fun repo(
        state: () -> StoredSessionState,
        user: () -> UserInfo?,
        signIn: suspend () -> Unit,
        gate: SignInGate,
    ) = SupabaseSocialAuthRepository(
        clientProvider = { mockk(relaxed = true) },
        signInBlock = { signIn() },
        userProvider = { user() },
        awaitSessionLoad = {},
        stateProvider = { state() },
        gate = gate,
    )

    @Test
    fun `saved session still loading after the wait creates no account`() = runBlocking {
        val signIns = AtomicInteger(0)
        val r = repo({ StoredSessionState.LOADING }, { null }, { signIns.incrementAndGet() }, SignInGate())

        val result = r.ensureTvAuthenticated()
        assertTrue(result.isFailure)
        if (!IsolatedTestBuild.active) assertTrue(result.exceptionOrNull() is SessionNotReadyException)
        assertEquals(0, signIns.get())
    }

    @Test
    fun `saved session that cannot be refreshed during an outage is kept, not replaced`() = runBlocking {
        val signIns = AtomicInteger(0)
        val r = repo({ StoredSessionState.REFRESH_FAILED }, { null }, { signIns.incrementAndGet() }, SignInGate())

        repeat(3) {
            val result = r.ensureTvAuthenticated()
            assertTrue(result.isFailure)
            if (!IsolatedTestBuild.active) assertTrue(result.exceptionOrNull() is SessionNotReadyException)
        }
        assertEquals(0, signIns.get())
    }

    @Test
    fun `Rooms and Connect Phone signing in at the same time create one account`() = runBlocking {
        val signIns = AtomicInteger(0)
        var currentUserState: UserInfo? = null
        val shared = SignInGate()
        val signIn: suspend () -> Unit = {
            kotlinx.coroutines.delay(100) // network
            signIns.incrementAndGet()
            currentUserState = dummyUser
        }
        // Two repositories, as SupabaseRoomRepository and TvPairingService each build their own.
        val rooms = repo({ StoredSessionState.SIGNED_OUT }, { currentUserState }, signIn, shared)
        val pairing = repo({ StoredSessionState.SIGNED_OUT }, { currentUserState }, signIn, shared)

        val results = (1..6).map { n ->
            async(Dispatchers.Default) { (if (n % 2 == 0) rooms else pairing).ensureTvAuthenticated() }
        }.awaitAll()

        if (IsolatedTestBuild.active) {
            results.forEach { assertRefused(it) }
            assertEquals(0, signIns.get())
        } else {
            assertTrue(results.all { it.isSuccess })
            assertEquals(1, signIns.get())
        }
    }

    @Test
    fun `outage backs off instead of retrying on every screen open`() = runBlocking {
        if (IsolatedTestBuild.active) return@runBlocking
        val attempts = AtomicInteger(0)
        var now = 1_000_000L
        val gate = SignInGate(clock = { now })
        val r = repo({ StoredSessionState.SIGNED_OUT }, { null }, {
            attempts.incrementAndGet()
            throw java.io.IOException("timeout")
        }, gate)

        assertTrue(r.ensureTvAuthenticated().isFailure)
        assertEquals(1, attempts.get())
        // Reopening the screen within 15 s does not call the server again.
        now += 10_000
        assertTrue(r.ensureTvAuthenticated().isFailure)
        assertEquals(1, attempts.get())
        // After the wait one more attempt, then the wait doubles (30 s).
        now += 6_000
        assertTrue(r.ensureTvAuthenticated().isFailure)
        assertEquals(2, attempts.get())
        now += 20_000
        assertTrue(r.ensureTvAuthenticated().isFailure)
        assertEquals(2, attempts.get())
        now += 11_000
        assertTrue(r.ensureTvAuthenticated().isFailure)
        assertEquals(3, attempts.get())
    }

    @Test
    fun `backoff is capped at five minutes and a rate limit waits at least a minute`() {
        var now = 0L
        val gate = SignInGate(clock = { now })
        assertEquals(60_000L, gate.onFailure(rateLimited = true))
        gate.onSuccess()
        assertEquals(0L, gate.remainingWaitMs())
        val waits = (1..10).map { gate.onFailure(rateLimited = false) }
        assertEquals(15_000L, waits.first())
        assertEquals(SignInGate.MAX_BACKOFF_MS, waits.last())
        assertTrue(waits.all { it <= SignInGate.MAX_BACKOFF_MS })
    }

    @Test
    fun `success after an outage clears the wait`() = runBlocking {
        if (IsolatedTestBuild.active) return@runBlocking
        var now = 0L
        var fail = true
        var currentUserState: UserInfo? = null
        val gate = SignInGate(clock = { now })
        val r = repo({ StoredSessionState.SIGNED_OUT }, { currentUserState }, {
            if (fail) throw java.io.IOException("down")
            currentUserState = dummyUser
        }, gate)

        assertTrue(r.ensureTvAuthenticated().isFailure)
        now += 16_000
        fail = false
        assertTrue(r.ensureTvAuthenticated().isSuccess)
        assertEquals(0L, gate.remainingWaitMs())
    }
}
