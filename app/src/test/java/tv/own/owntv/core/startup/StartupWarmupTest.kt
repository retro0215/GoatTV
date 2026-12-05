package tv.own.owntv.core.startup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** ANR-001: the shell's singleton graph is built off the main thread, never twice, and never holds the first screen. */
class StartupWarmupTest {

    private var clock = 0L
    private fun warmup(targets: List<StartupWarmup.Target>, ceilingMs: Long = 5_000, dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default) =
        StartupWarmup(targets, dispatcher, ceilingMs, nowMs = { clock })

    @Test(timeout = 5_000)
    fun `resolves every target on the worker dispatcher, not the caller's thread, then reports ready`() = runBlocking {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "warmup-worker") }
        try {
            val threads = mutableListOf<String>()
            val w = warmup(List(3) { i -> StartupWarmup.Target("t$i") { synchronized(threads) { threads += Thread.currentThread().name.substringBefore(" @coroutine") } } }, dispatcher = worker.asCoroutineDispatcher())
            assertFalse(w.ready.value)
            val caller = Thread.currentThread().name.substringBefore(" @coroutine")
            val r = w.run()
            assertEquals(3, r.resolved)
            assertTrue(r.failed.isEmpty())
            assertFalse(r.timedOut)
            assertEquals(listOf("warmup-worker", "warmup-worker", "warmup-worker"), threads)
            assertNotEquals(caller, threads.first())
            assertTrue(w.ready.value)
        } finally { worker.shutdownNow() }
    }

    @Test(timeout = 5_000)
    fun `a failing target is reported, the rest still resolve, and the first screen is released`() = runBlocking {
        val done = mutableListOf<String>()
        val w = warmup(listOf(
            StartupWarmup.Target("a") { done += "a" },
            StartupWarmup.Target("broken") { error("constructor failed") },
            StartupWarmup.Target("c") { done += "c" },
        ))
        val r = w.run()
        assertEquals(listOf("a", "c"), done)
        assertEquals(2, r.resolved)
        assertEquals(listOf("broken"), r.failed)
        assertTrue("a failure falls back to today's path instead of holding the window", w.ready.value)
    }

    @Test(timeout = 5_000)
    fun `a stalled constructor is reported at the ceiling, and the first screen is never handed a lookup it would block on`() = runBlocking {
        val release = CountDownLatch(1)
        val slow = java.util.concurrent.atomic.AtomicInteger()
        val w = warmup(listOf(StartupWarmup.Target("stalls") { release.await(10, TimeUnit.SECONDS) }), ceilingMs = 200)
        val run = async(Dispatchers.Default) { w.run(onSlow = { slow.incrementAndGet() }) }
        while (slow.get() == 0) Thread.sleep(10)
        Thread.sleep(100)
        assertFalse("still waiting: the main thread would wait on the worker's Koin lock", w.ready.value)
        release.countDown()
        val r = run.await()
        assertTrue(r.timedOut)
        assertEquals(1, slow.get())
        assertTrue(w.ready.value)
    }

    @Test(timeout = 5_000)
    fun `cancelling the caller (Activity destroyed) still releases anything waiting for ready`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w = warmup(listOf(StartupWarmup.Target("slow") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }))
        val job = async(Dispatchers.Default) { w.run() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(w.ready.value)
        release.countDown()
    }

    @Test(timeout = 5_000)
    fun `markReady releases waiters without resolving anything (recovery screens)`() {
        val calls = AtomicInteger()
        val w = warmup(listOf(StartupWarmup.Target("x") { calls.incrementAndGet() }))
        w.markReady()
        assertTrue(w.ready.value)
        assertEquals(0, calls.get())
    }

    /** The race the design relies on: Koin builds a single once even when the warm-up and the main thread ask together. */
    @Test(timeout = 10_000)
    fun `a single requested by the warm-up and the main thread at once is created exactly once`() = runBlocking {
        class Heavy
        val constructions = AtomicInteger()
        val inside = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val koin = koinApplication {
            modules(module {
                single { constructions.incrementAndGet(); inside.countDown(); proceed.await(5, TimeUnit.SECONDS); Heavy() }
            })
        }.koin
        val w = warmup(listOf(StartupWarmup.Target("Heavy") { koin.get<Heavy>() }))
        val warm = async(Dispatchers.Default) { w.run() }
        assertTrue("the warm-up is inside the constructor", inside.await(2, TimeUnit.SECONDS))
        val mainSide = CompletableDeferred<Heavy>()
        val main = Thread { mainSide.complete(koin.get()) }.apply { start() }
        Thread.sleep(100) // the "main thread" now waits on Koin's lock for the same instance
        proceed.countDown()
        val fromMain = withTimeout(3_000) { mainSide.await() }
        warm.await()
        main.join(2_000)
        assertEquals(1, constructions.get())
        assertSame(koin.get<Heavy>(), fromMain)
    }

    @Test fun `the warm-up list holds no playback engine, ViewModel or UI type, and every target is a Koin single`() {
        val src = source("core/startup/StartupWarmup.kt")
        val list = src.substringAfter("fun shellGraph(koin: Koin): List<Target> = listOf(").substringBefore("\n        )")
        val targets = Regex("""koin\.target<([\w.]+)>\(\)""").findAll(list).map { it.groupValues[1] }.toList()
        assertEquals(23, targets.size)
        for (banned in listOf("OwnTVPlayer", "LivePreviewEngine", "HeroPreviewEngine", "PlaybackSession", "ViewModel", "Multiscreen", "ExoPlayer")) {
            assertFalse(banned, targets.any { it.contains(banned) })
        }
        val di = File(root(), "di").listFiles()!!.filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        for (fq in targets) {
            val simple = fq.substringAfterLast('.')
            val declared = Regex("""single\s*\{[^}]*\b$simple\b""").containsMatchIn(di) ||
                Regex("""single\s*\{\s*get<[\w.]*OwnTVDatabase>\(\)\.${simple.replaceFirstChar { it.lowercase() }}\(\)""").containsMatchIn(di) ||
                Regex("""single\s*\{\s*\n\s*[\w.]*\b$simple\(""").containsMatchIn(di)
            assertTrue("$simple must be a single (a factory would be built again on the main thread)", declared)
        }
    }

    @Test fun `the ShellViewModel and ProfilesViewModel constructor dependencies are all warmed`() {
        val warm = source("core/startup/StartupWarmup.kt")
        fun params(file: String, cls: String) = source(file).substringAfter("class $cls(").substringBefore(") : ViewModel()")
            .lines().mapNotNull { Regex(""":\s*([\w.]+)\??\s*(=.*)?,?$""").find(it.trim())?.groupValues?.get(1)?.substringAfterLast('.') }
        val needed = (params("features/shell/ShellViewModel.kt", "ShellViewModel") + params("features/profiles/ProfilesViewModel.kt", "ProfilesViewModel")).toSet()
        assertTrue(needed.size >= 20)
        for (n in needed) assertTrue("$n is resolved by the warm-up", warm.contains(".$n>()"))
    }

    private fun root(): File = File("src/main/java/tv/own/owntv").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv")
    private fun source(name: String) = File(root(), name).readText()
}
