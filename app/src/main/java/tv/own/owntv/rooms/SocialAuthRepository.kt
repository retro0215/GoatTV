package tv.own.owntv.rooms

import android.util.Log
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.diagnostics.SafeLog

interface SocialAuthRepository {
    val currentUser: UserInfo?
    val currentProfile: StateFlow<SocialProfile?>
    val isAuthenticated: Boolean

    suspend fun refreshProfile(): Result<SocialProfile?>
    suspend fun signOut(): Result<Unit>
    suspend fun ensureTvAuthenticated(): Result<UserInfo>
    suspend fun currentUserId(): String?
    suspend fun isAnonymous(): Boolean
    suspend fun signOutDeviceSession(): Result<Unit>
}

/** Where the TV's saved Supabase session stands, as far as signing in is concerned. */
enum class StoredSessionState {
    /** A session is loaded: reuse it. */
    AUTHENTICATED,
    /** The saved session is still being read from storage (or refreshed for the first time). */
    LOADING,
    /** A saved session exists but could not be refreshed (server unreachable): keep it, do not replace it. */
    REFRESH_FAILED,
    /** Nothing saved: the only state in which a new anonymous user may be created. */
    SIGNED_OUT,
}

/** The sign-in could not be decided yet; the caller shows its usual error with Retry. Nothing was created. */
class SessionNotReadyException(message: String) : IllegalStateException(message)

/**
 * Process-wide sign-in gate. Social Rooms and Connect Phone each build their own repository, so the
 * lock and the retry wait must be shared, or the two screens could each create an anonymous user.
 */
class SignInGate(private val clock: () -> Long = System::currentTimeMillis) {
    internal val mutex = Mutex()
    @Volatile private var retryAtMs = 0L
    @Volatile private var failures = 0

    fun remainingWaitMs(): Long = (retryAtMs - clock()).coerceAtLeast(0L)

    fun onSuccess() {
        failures = 0
        retryAtMs = 0L
    }

    /** Rate limits wait at least 60 s; other failures (outage, timeout, 5xx) back off 15 s, 30 s, 60 s ... 5 min. */
    fun onFailure(rateLimited: Boolean): Long {
        failures = (failures + 1).coerceAtMost(16)
        val backoff = (FIRST_BACKOFF_MS shl (failures - 1).coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MS)
        val wait = if (rateLimited) maxOf(RATE_LIMIT_WAIT_MS, backoff) else backoff
        retryAtMs = clock() + wait
        return wait
    }

    companion object {
        const val FIRST_BACKOFF_MS = 15_000L
        const val MAX_BACKOFF_MS = 300_000L
        const val RATE_LIMIT_WAIT_MS = 60_000L
        val Shared = SignInGate()
    }
}

class SupabaseSocialAuthRepository(
    private val clientProvider: () -> io.github.jan.supabase.SupabaseClient = { SupabaseClientProvider.client },
    private val signInBlock: suspend (io.github.jan.supabase.SupabaseClient) -> Unit = { it.auth.signInAnonymously() },
    private val userProvider: (io.github.jan.supabase.SupabaseClient) -> UserInfo? = { it.auth.currentUserOrNull() },
    // The saved session is read from storage in the background after the client is created; until that
    // finishes currentUserOrNull() is null. Deciding then would replace the saved anonymous user.
    private val awaitSessionLoad: suspend (io.github.jan.supabase.SupabaseClient) -> Unit = {
        withTimeoutOrNull(SESSION_LOAD_TIMEOUT_MS) { it.auth.awaitInitialization() }
    },
    private val stateProvider: (io.github.jan.supabase.SupabaseClient) -> StoredSessionState = ::storedSessionState,
    private val gate: SignInGate = SignInGate.Shared,
) : SocialAuthRepository {
    private val client: io.github.jan.supabase.SupabaseClient by lazy { clientProvider() }

    override val currentUser: UserInfo?
        get() = userProvider(client)

    override val isAuthenticated: Boolean
        get() = currentUser != null

    private val _currentProfile = MutableStateFlow<SocialProfile?>(null)
    override val currentProfile: StateFlow<SocialProfile?> = _currentProfile.asStateFlow()

    override suspend fun refreshProfile(): Result<SocialProfile?> {
        return runCatching {
            val user = currentUser ?: return@runCatching null
            val profileDto = client.postgrest["profiles"]
                .select {
                    filter { eq("id", user.id) }
                }
                .decodeSingleOrNull<SocialProfileDto>()

            val profile = profileDto?.toDomain()
            _currentProfile.value = profile
            profile
        }
    }

    override suspend fun signOut(): Result<Unit> {
        return runCatching {
            client.auth.signOut()
            _currentProfile.value = null
        }
    }

    override suspend fun ensureTvAuthenticated(): Result<UserInfo> {
        // Anonymous sign-in creates a backend user; the isolated test APK never does that.
        if (tv.own.owntv.core.isolation.IsolatedTestBuild.active) {
            return Result.failure(IllegalStateException(tv.own.owntv.core.isolation.IsolatedTestBuild.REFUSED))
        }
        awaitStoredSession()
        userProvider(client)?.let {
            Log.d("SocialAuth", "ROOM_AUTH_REUSE: existing session valid") // SEC-004: no user id
            return Result.success(it)
        }
        notReady()?.let { return Result.failure(it) }
        coolingDown()?.let { return Result.failure(it) }

        return gate.mutex.withLock {
            // Another screen may have signed in, or failed, while this call waited for the lock.
            userProvider(client)?.let {
                Log.d("SocialAuth", "ROOM_AUTH_REUSE: acquired lock, session already established")
                return@withLock Result.success(it)
            }
            notReady()?.let { return@withLock Result.failure(it) }
            coolingDown()?.let { return@withLock Result.failure(it) }

            Log.d("SocialAuth", "ROOM_AUTH_START: attempting anonymous sign-in")
            try {
                signInBlock(client)
                val user = userProvider(client) ?: throw IllegalStateException("Failed to sign in anonymously")
                gate.onSuccess()
                Log.d("SocialAuth", "ROOM_AUTH_READY: anonymous sign-in successful")
                Result.success(user)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: ""
                val isRateLimit = msg.contains("429") || msg.contains("rate limit") || msg.contains("over_request_rate_limit") || msg.contains("over_email_send_rate_limit")
                val waitSec = gate.onFailure(isRateLimit) / 1000
                if (isRateLimit) {
                    SafeLog.e("SocialAuth", "ROOM_AUTH_RATE_LIMITED: hit rate limit (429), retry in ${waitSec}s: $msg", e)
                } else {
                    SafeLog.e("SocialAuth", "ROOM_AUTH_ERROR: anonymous sign-in failed, retry in ${waitSec}s: $msg", e)
                }
                Result.failure(e)
            }
        }
    }

    /** A failure when a saved session may exist but is not usable yet; null when signing in is allowed. */
    private fun notReady(): SessionNotReadyException? = when (stateProvider(client)) {
        StoredSessionState.LOADING -> {
            SafeLog.w("SocialAuth", "ROOM_AUTH_WAIT: saved session still loading")
            SessionNotReadyException("Saved session is still loading")
        }
        StoredSessionState.REFRESH_FAILED -> {
            SafeLog.w("SocialAuth", "ROOM_AUTH_WAIT: saved session could not be refreshed")
            SessionNotReadyException("Saved session could not be refreshed")
        }
        StoredSessionState.AUTHENTICATED, StoredSessionState.SIGNED_OUT -> null
    }

    private fun coolingDown(): IllegalStateException? {
        val remainingSec = (gate.remainingWaitMs() + 999) / 1000
        if (remainingSec <= 0) return null
        SafeLog.w("SocialAuth", "ROOM_AUTH_RATE_LIMITED: in cooldown for ${remainingSec}s")
        return IllegalStateException("Authentication rate limited. Cooldown active for ${remainingSec}s.")
    }

    override suspend fun currentUserId(): String? {
        awaitStoredSession()
        return userProvider(client)?.id
    }

    override suspend fun isAnonymous(): Boolean {
        awaitStoredSession()
        return userProvider(client)?.isAnonymous == true
    }

    /** Suspends (never blocks a thread) for at most SESSION_LOAD_TIMEOUT_MS; the state check decides after. */
    private suspend fun awaitStoredSession() {
        try {
            awaitSessionLoad(client)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLog.w("SocialAuth", "ROOM_AUTH_SESSION_LOAD: wait failed (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val SESSION_LOAD_TIMEOUT_MS = 10_000L
    }

    override suspend fun signOutDeviceSession(): Result<Unit> {
        return signOut()
    }
}

/** Maps the library status; anything unreadable counts as LOADING, so no account is created on a guess. */
internal fun storedSessionState(client: io.github.jan.supabase.SupabaseClient): StoredSessionState =
    runCatching {
        when (client.auth.sessionStatus.value) {
            is io.github.jan.supabase.auth.status.SessionStatus.Authenticated -> StoredSessionState.AUTHENTICATED
            is io.github.jan.supabase.auth.status.SessionStatus.Initializing -> StoredSessionState.LOADING
            is io.github.jan.supabase.auth.status.SessionStatus.RefreshFailure -> StoredSessionState.REFRESH_FAILED
            is io.github.jan.supabase.auth.status.SessionStatus.NotAuthenticated -> StoredSessionState.SIGNED_OUT
        }
    }.getOrDefault(StoredSessionState.LOADING)
