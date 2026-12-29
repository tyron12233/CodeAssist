package dev.ide.android.fork

import android.content.Context
import dev.ide.android.R8ForkSupport
import dev.ide.lang.kotlin.compile.KotlinCompileRequest
import dev.ide.lang.kotlin.compile.KotlinCompileResult
import dev.ide.lang.kotlin.compile.KotlinCompileWire
import dev.ide.lang.kotlin.compile.KotlinCompilerBackend
import dev.ide.lang.kotlin.compile.KotlinDiagnostic
import dev.ide.lang.kotlin.compile.KotlinDiagnosticSeverity
import dev.ide.platform.ForkHeapRecord
import dev.ide.platform.log.Log
import dev.ide.platform.log.Logger
import java.io.BufferedReader
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs Kotlin compiles in PERSISTENT forked command-line VMs instead of the app's own process.
 *
 * An app process's managed heap is capped at the device's `dalvik.vm.heapsize` (576MB on the measured
 * devices) no matter the physical RAM, and the Kotlin compiler shares that heap with the editor engine. A VM
 * launched from the command line is not a zygote app process, so its `-Xmx` can exceed the cap, which is the
 * same reason [dev.ide.android.ForkedR8Shrinker] forks R8.
 *
 * Unlike R8 the VM is not per invocation. R8's pass is one whole-program run with no reusable state, whereas
 * kotlinc's cost is dominated by state a fork throws away: class-loading the compiler, standing up
 * IntelliJ-core's application environment, and reading `android.jar`, the stdlib and every library jar, which
 * `KotlinEnvironmentKeepAlive` deliberately keeps warm across compiles. Measured on device, a fork per
 * compile costs several times a warm in-process compile and never improves. So a worker ([KotlincWorkerMain])
 * is started once and reused for the rest of the session, and the warm environment lives inside it.
 *
 * Everything degrades to [fallback], the in-process compiler, rather than failing a build: no launcher, a
 * device whose RAM cannot back a fork, a worker that will not start, a worker that dies mid-compile, or a
 * protocol error. After [MAX_WORKER_FAILURES] such failures the fork is abandoned for the rest of the
 * session, so a device where this cannot work pays the cost once rather than on every module.
 *
 * The one exception is a worker that DIES mid-compile on Android 11 or older ([ART_JIT_CRASHES]): there the
 * cause is ART's JIT miscompiling the compiler's own code (#1748), and the in-process compiler runs that same
 * code under the same JIT, in the build process, which it then takes down. Such a compile fails the module with
 * that explanation instead.
 *
 * The forked VMs use the same launchers as the R8 fork, so a fork that aborts on startup is already
 * attributed to a tool VM rather than to the app by `dev.ide.platform.ForkedToolVm.isToolVmCrash`.
 */
class ForkedKotlinCompiler(
    context: Context,
    /** The "Kotlin compiler execution" setting: `forked` (default) or `inprocess`. Null/unknown → forked. */
    private val modeProvider: () -> String? = { null },
    /** The "Kotlin compiler VM heap" setting in MB, or null for [DEFAULT_XMX_MB]. */
    private val maxHeapMbProvider: () -> Int? = { null },
    /** The "Kotlin compiler VMs" setting: how many workers may run at once. Null/0 → [DEFAULT_WORKERS]. */
    private val workerCountProvider: () -> Int? = { null },
    private val fallback: KotlinCompilerBackend,
) : KotlinCompilerBackend {

    private val log = Log.logger("ide.mem")
    private val appContext = context.applicationContext

    /** Working root for the fork: request/response files, the workers' `java.io.tmpdir`, plugin dex cache. */
    private val workRoot: Path = File(appContext.cacheDir, "kotlinc-fork").toPath()

    /**
     * The fork's classpath: the app's own installed APK(s). They carry the dexed compiler, the IntelliJ
     * platform, the ART shims baked in by the `dev.ide.kotlinc-art` instrumentation, AND the resources the
     * compiler reads off its own classloader (`compiler.version`, `META-INF/services`, the bundled
     * `kotlin-stdlib.jar`). Extracted `.dex` files hold classes but no resources, so they cannot serve here.
     */
    private val forkClasspath: String = (
        listOfNotNull(appContext.applicationInfo.sourceDir) +
            (appContext.applicationInfo.splitSourceDirs?.toList() ?: emptyList())
        ).filter { File(it).isFile }.joinToString(File.pathSeparator)

    /**
     * On Android 12 and 12L, how to start the worker so that ART uses the verification it did when the app was
     * installed: the R8 asset (which carries the bootstrap) as the VM's class path, and the bootstrap's arguments.
     * Null elsewhere, and when the install record cannot be used.
     *
     * A VM started as `dalvikvm -cp base.apk` has another class-loader context than the app, so ART drops that
     * record and verifies the compiler as it loads, and that release's JIT sends interface calls in such code to
     * the wrong method. In the compiler that is the SIGSEGV under `PsiBuilderImpl.bind` on Android 12 that
     * `FastutilInterfaceDispatchArtPass` patches at two call sites; this takes the cause away for the whole VM.
     * See [dev.ide.lang.jdt.compat.InstalledAppMain].
     */
    private fun installedAppLaunch(launcher: String): Pair<String, List<String>>? {
        val mainPrefix = R8ForkSupport.installedAppMain(appContext, launcher) ?: return null
        val bootstrapDex = R8ForkSupport.extractR8Zip(appContext) ?: return null
        return bootstrapDex.absolutePath to mainPrefix
    }

    /** Which heaps a forked VM has started with, and aborted at, on this OS build; see [ForkHeapRecord]. */
    private val heapRecord = ForkHeapRecord(
        File(appContext.noBackupFilesDir, "fork-heap.properties"),
        android.os.Build.FINGERPRINT.orEmpty(),
    )

    // --- pool state ---------------------------------------------------------------------------------------
    // `slots` bounds how many workers exist at once; `idle` holds the started-and-healthy ones. A caller takes
    // a slot, then an idle worker or a newly started one, and returns the worker to `idle` when done. A worker
    // that died is simply not returned, so its slot is free for a fresh one.

    private val slots: Semaphore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { Semaphore(workerCount(), true) }
    private val idle = ArrayDeque<Worker>()
    private val failures = AtomicInteger()

    @Volatile
    private var forkUnusable: String? = null

    /** Warm-ups holding a worker right now, so a compile that waits for one can say what it waits on. */
    private val warmingUp = AtomicInteger()

    override fun compile(request: KotlinCompileRequest): KotlinCompileResult = compile(request) {}

    override fun compile(request: KotlinCompileRequest, status: (String) -> Unit): KotlinCompileResult {
        unusableReason()?.let {
            status("Compiling Kotlin in-process ($it)")
            return fallback.compile(request, status)
        }
        return withWorker(
            status = status,
            onUnavailable = { fallback.compile(request, status) },
            onCrashed = { reason -> crashedResult(reason) },
            body = { worker ->
                status("Compiling in the Kotlin compiler VM (${worker.xmxMb} MB heap)")
                worker.compile(request)
            },
        )
    }

    override fun warmUp(bootClasspath: List<Path>) {
        // Only the process that builds calls this (its build runner does, once, at project open), so warm the
        // path its compiles will take: the worker, or the in-process fallback when forking is unusable.
        if (unusableReason() != null) {
            fallback.warmUp(bootClasspath)
            return
        }
        // Starting the worker IS most of the warm-up (the VM boot and the compiler class-load); the `W`
        // command then pays the environment stand-up inside it, exactly as the in-process warm-up does.
        warmingUp.incrementAndGet()
        try {
            // A warm-up compiles a file too, so after a crash it is skipped rather than run in-process.
            withWorker(status = {}, onUnavailable = { fallback.warmUp(bootClasspath) }, onCrashed = {}) { worker ->
                worker.warmUp(bootClasspath)
            }
        } finally {
            warmingUp.decrementAndGet()
        }
    }

    override fun close() {
        val dead: List<Worker>
        synchronized(idle) {
            dead = idle.toList()
            idle.clear()
        }
        dead.forEach { it.kill() }
        // Slots are not returned here: a worker holding one is mid-compile and will return its own slot.
        log.info("forked-kotlinc: closed ${dead.size} idle worker(s)")
    }

    // --- worker lease --------------------------------------------------------------------------------------

    /**
     * Run [body] on a healthy worker, starting one if the pool has a free slot. Falls back to
     * [onUnavailable] when no worker could be obtained or the call failed, which is always recoverable by
     * the in-process path.
     *
     * A first failure is retried once on a FRESH worker rather than going straight in-process, because the
     * likeliest cause is a worker that exited between compiles: the idle timeout is a designed event, and the
     * OS may reclaim a worker at any time. Neither is a reason to compile a whole module in-process, and
     * neither should count toward [MAX_WORKER_FAILURES] when the retry succeeds, or a few quiet gaps would
     * disable forking for the session. Only a failure that survives the retry is counted and fallen back on.
     *
     * A worker that stayed alive but did not answer in time is NOT retried: it was still working on the same
     * request, and a fresh worker would only spend that long again before the in-process fallback runs it a
     * third time.
     */
    private fun <T> withWorker(
        status: (String) -> Unit,
        onUnavailable: () -> T,
        /** What a call answers instead of [onUnavailable] when the worker died on a device with [ART_JIT_CRASHES]. */
        onCrashed: (reason: String) -> T,
        body: (Worker) -> T,
    ): T {
        if (!slots.tryAcquire()) {
            val busyWith = if (warmingUp.get() > 0) "it is still warming up" else "another module is compiling"
            status("Waiting for the Kotlin compiler VM: $busyWith")
            if (!slots.tryAcquire(SLOT_WAIT_SEC, TimeUnit.SECONDS)) {
                log.warn("forked-kotlinc: no worker slot after ${SLOT_WAIT_SEC}s; compiling in-process")
                status("The Kotlin compiler VM stayed busy for ${SLOT_WAIT_SEC / 60} min; compiling in-process")
                return onUnavailable()
            }
        }
        try {
            var lastFailure: Throwable? = null
            for (attempt in 0 until ATTEMPTS) {
                // Only the first attempt may reuse a pooled worker; a retry always starts a fresh VM, since
                // the pooled one is exactly what just failed.
                val worker = (if (attempt == 0) takeIdle() else null) ?: startWorker(status) ?: break
                try {
                    val result = body(worker)
                    synchronized(idle) { idle.addLast(worker) }   // healthy: back in the pool
                    return result
                } catch (t: Throwable) {
                    worker.kill()
                    lastFailure = t
                    if (t is WorkerTimeout) break
                    if (attempt < ATTEMPTS - 1 && forkUnusable == null) {
                        log.info("forked-kotlinc: worker lost (${t.message}); retrying on a fresh one")
                        status("The Kotlin compiler VM stopped; retrying on a fresh one")
                    }
                }
            }
            if (lastFailure is WorkerDied && ART_JIT_CRASHES) {
                // Not counted toward abandoning the fork: that would only send later modules in-process, where the
                // same crash ends the build process. The next compile tries a fresh worker again.
                val reason = lastFailure.message ?: "the worker exited"
                log.warn("forked-kotlinc: worker crashed on Android ${android.os.Build.VERSION.SDK_INT} ($reason); not compiling in-process")
                status("The Kotlin compiler VM crashed; not retrying in-process on this Android version")
                return onCrashed(reason)
            }
            lastFailure?.let { noteFailure(it.message ?: it.javaClass.name) }
            status(
                "Compiling Kotlin in-process: " +
                    (forkUnusable ?: lastFailure?.let { if (it is WorkerTimeout) "the compiler VM stopped answering" else "the compiler VM failed" }
                        ?: "no compiler VM could start"),
            )
            return onUnavailable()
        } finally {
            slots.release()
        }
    }

    private fun crashedResult(reason: String): KotlinCompileResult {
        val message = "The Kotlin compiler crashed. Android ${android.os.Build.VERSION.RELEASE}'s runtime is known to " +
            "miscompile parts of the Kotlin compiler, and compiling in the build process instead would crash it the " +
            "same way. Build again; if it keeps failing, please add to " +
            "https://github.com/tyron12233/CodeAssist/issues/1748"
        return KotlinCompileResult(
            success = false,
            messages = listOf("error: $message", "worker: $reason"),
            diagnostics = listOf(KotlinDiagnostic(KotlinDiagnosticSeverity.ERROR, message)),
        )
    }

    private fun takeIdle(): Worker? {
        while (true) {
            val w = synchronized(idle) { idle.pollFirst() } ?: return null
            if (w.isAlive()) return w
            log.info("forked-kotlinc: dropping a worker that exited while idle")
        }
    }

    /** Start a worker at the largest heap this device can back, stepping down the ladder. Null if none start. */
    private fun startWorker(status: (String) -> Unit): Worker? {
        val launcher = R8ForkSupport.launcher() ?: run { disable("no forked-VM launcher on this device"); return null }
        val requested = (maxHeapMbProvider() ?: DEFAULT_XMX_MB).coerceAtLeast(MIN_XMX_MB)
        // Drop the heaps this device's RAM visibly cannot back before trying any: a VM that cannot reserve its
        // region space ABORTS, and the OS files that abort under this package as a native crash.
        // Where ART's JIT crashes in the compiler ([ART_JIT_CRASHES]), compiling in-process is not a fallback but
        // the failure itself: the app's own JIT inlines through the compiler's polymorphic call sites and takes
        // the build process down (#1748). So a device too small for the usual heaps still forks, at a heap that
        // fits (the in-process compiler manages under the app's own ~512MB cap), because only a fork can turn
        // JIT inlining off. A project too big for that heap fails its module with the worker-death explanation
        // below instead of crashing the build process.
        val ladder = if (ART_JIT_CRASHES) FALLBACK_LADDER + LOW_RAM_LADDER else FALLBACK_LADDER
        val candidates = R8ForkSupport.affordableHeaps(
            appContext, (listOf(requested) + ladder.filter { it < requested }).distinct(),
        )
        if (candidates.isEmpty()) {
            disable("${R8ForkSupport.totalMemMb(appContext)}MB of device RAM can't back a Kotlin compiler VM")
            return null
        }
        status("Starting the Kotlin compiler VM")
        // Heaps this device's runtime has already shown it cannot place are not asked for again: each such
        // start is an aborted VM, filed as a crash of this app ([heapRecord]). If the record rules out every
        // candidate it is not believed, so a wrong record cannot switch the compiler VM off.
        val startable = candidates.filterNot { heapRecord.refuses(it) }.ifEmpty { candidates }
        val aborted = ArrayList<Int>()
        for (xmx in startable) {
            var abortedHere = false
            val onAbort = { abortedHere = true }
            // Android 12: start the worker under the app's own class-loader arrangement first, so ART uses the
            // verification it did at install ([installedAppLaunch]); a plain launch is the way back.
            val verified = installedAppLaunch(launcher)?.let { launch ->
                runCatching { Worker.start(launcher, xmx, workRoot, forkClasspath, log, launch, onAbort) }
                    .onFailure { log.warn("forked-kotlinc: verified launch at ${xmx}MB failed (${it.message}); starting it plainly") }
                    .getOrNull()
            }
            val worker = verified ?: runCatching { Worker.start(launcher, xmx, workRoot, forkClasspath, log, onAborted = onAbort) }
                .getOrElse {
                    log.warn("forked-kotlinc: worker at ${xmx}MB failed to start: ${it.message}")
                    null
                }
            if (worker != null) {
                log.info(
                    "forked-kotlinc: worker up in $launcher -Xmx${xmx}m " +
                        "(vs the ${Runtime.getRuntime().maxMemory() / MB}MB app heap cap)",
                )
                // A larger heap that aborted where this one starts was refused for its size; remember it.
                heapRecord.started(xmx)
                aborted.forEach { heapRecord.refused(it) }
                if (xmx < requested) {
                    val limit = heapRecord.smallestRefusedMb?.takeIf { it <= requested }
                    val why = if (limit != null) "this device's Android runtime cannot start a compiler VM of $limit MB or more"
                        else "this device cannot back the $requested MB asked for"
                    log.info("forked-kotlinc: the compiler VM has ${xmx}MB, not the ${requested}MB set: $why")
                    status("Kotlin compiler VM: $xmx MB ($why)")
                }
                return worker
            }
            if (abortedHere) aborted += xmx
        }
        noteFailure("no worker started at ${candidates.last()}MB or above")
        return null
    }

    private fun workerCount(): Int =
        (workerCountProvider()?.takeIf { it > 0 } ?: DEFAULT_WORKERS).coerceIn(1, MAX_WORKERS)

    /** Null while forking may still be attempted; a reason string once it has been abandoned or turned off. */
    private fun unusableReason(): String? {
        forkUnusable?.let { return it }
        if (modeProvider()?.lowercase() == MODE_INPROCESS) return "Kotlin compiler execution = In-process"
        return null
    }

    private fun noteFailure(reason: String) {
        val n = failures.incrementAndGet()
        log.warn("forked-kotlinc: worker failure $n/$MAX_WORKER_FAILURES ($reason); compiling in-process")
        if (n >= MAX_WORKER_FAILURES) disable("$MAX_WORKER_FAILURES worker failures")
    }

    private fun disable(reason: String) {
        if (forkUnusable == null) {
            forkUnusable = reason
            log.warn("forked-kotlinc: $reason → in-process Kotlin compiler for this session")
        }
        close()
    }

    // --- one forked VM -------------------------------------------------------------------------------------

    /**
     * A single live worker VM and the control channel to it. Not thread-safe on its own; the pool hands one
     * out to a single caller at a time.
     */
    private class Worker(
        private val process: Process,
        /** The heap this VM was started with. */
        val xmxMb: Int,
        private val replies: LinkedBlockingQueue<String>,
        private val stderr: StderrTail,
        private val workRoot: Path,
    ) {
        private val writer = process.outputStream.bufferedWriter()

        fun isAlive(): Boolean = process.isAlive

        fun compile(request: KotlinCompileRequest): KotlinCompileResult {
            val id = nextId.incrementAndGet()
            val requestFile = workRoot.resolve("req-$id")
            val responseFile = workRoot.resolve("res-$id")
            try {
                KotlinCompileWire.writeRequest(request, requestFile)
                send("${KotlincWorkerMain.COMPILE} $requestFile $responseFile", COMPILE_TIMEOUT_SEC)
                return KotlinCompileWire.readResult(responseFile)
            } finally {
                runCatching { Files.deleteIfExists(requestFile) }
                runCatching { Files.deleteIfExists(responseFile) }
            }
        }

        fun warmUp(bootClasspath: List<Path>) {
            send("${KotlincWorkerMain.WARM_UP} ${bootClasspath.joinToString(":")}", WARM_UP_TIMEOUT_SEC)
        }

        /**
         * Send one command and await its reply. Any non-[KotlincWorkerMain.DONE] answer, a dead worker, or a
         * silent one is thrown, which costs this worker its life and sends the caller in-process.
         */
        private fun send(command: String, timeoutSec: Long) {
            writer.write(command)
            writer.newLine()
            writer.flush()
            val reply = replies.poll(timeoutSec, TimeUnit.SECONDS)
                ?: throw WorkerTimeout("worker did not answer within ${timeoutSec}s${stderr.suffix()}")
            if (reply == EOF) throw WorkerDied("worker exited mid-command${stderr.suffix()}")
            if (reply != KotlincWorkerMain.DONE) error("worker replied '$reply'${stderr.suffix()}")
        }

        fun kill() {
            runCatching { writer.close() }                 // closing stdin asks the worker to exit cleanly
            if (!runCatching { process.waitFor(SHUTDOWN_WAIT_SEC, TimeUnit.SECONDS) }.getOrDefault(false)) {
                runCatching { process.destroyForcibly() }
            }
            stderr.stop()
        }

        companion object {
            private val nextId = AtomicInteger()

            fun start(
                launcher: String,
                xmxMb: Int,
                workRoot: Path,
                forkClasspath: String,
                log: Logger,
                /** The class path holding the bootstrap main and that main's arguments, or null for a plain launch. */
                installedApp: Pair<String, List<String>>? = null,
                /** Called when the VM aborted (SIGABRT) before its handshake, which is how ART refuses a heap. */
                onAborted: () -> Unit = {},
            ): Worker? {
                Files.createDirectories(workRoot)
                // The forked VM has no app framework around it, so anything the compiler reads out of the
                // environment has to be handed over explicitly:
                //  - `kotlinc.art.home`: where the patched PathUtil finds the extension-point descriptors that
                //    IntelliJ-core reads off a real filesystem path (AndroidIde publishes it per process).
                //  - `java.io.tmpdir`: a command-line VM defaults to a path that does not exist under an app's
                //    sandbox, and the compiler creates temp files (the inline keep-rule file, the warm-up dir,
                //    the extracted bundled stdlib).
                //  - `kotlin.colors.enabled`: keeps `PlainTextMessageRenderer`'s initializer off jansi, which
                //    is not bundled. The worker never goes through kotlinc's CLI entry point, so nothing should
                //    reach it, but a NoClassDefFoundError there would kill the VM rather than fail one compile.
                val tmpDir = workRoot.resolve("tmp")
                Files.createDirectories(tmpDir)
                val vmArgs = buildList {
                    add("-Xmx${xmxMb}m")
                    add("-Djava.io.tmpdir=$tmpDir")
                    add("-Dkotlin.colors.enabled=false")
                    // ART's JIT on Android 11 and older miscompiles the compiler's FIR code when it inlines through
                    // an inline cache: Play's reports for 3.41.0 show calls into the heap or boot.art from JIT code
                    // in FirJavaFacadeKt.convertJavaMethodToFir/convertJavaFieldToFir, and crashes inside
                    // HInliner::TryInlinePolymorphicCall itself (#1748). The JIT reads -Xcompiler-option, and a
                    // zero inline budget turns its inliner off; methods still compile, only without inlining.
                    if (ART_JIT_CRASHES) {
                        add("-Xcompiler-option"); add("--inline-max-code-units=0")
                    }
                    System.getProperty("kotlinc.art.home")?.let { add("-Dkotlinc.art.home=$it") }
                }
                val cmd = buildList {
                    add(launcher); addAll(vmArgs)
                    if (installedApp != null) {
                        add("-cp"); add(installedApp.first); addAll(installedApp.second)
                    } else {
                        add("-cp"); add(forkClasspath)
                    }
                    add(KotlincWorkerMain::class.java.name)
                    add(KotlincWorkerMain.PROTOCOL_ARG); add(KotlinCompileWire.PROTOCOL_VERSION.toString())
                    add(KotlincWorkerMain.IDLE_EXIT_ARG); add(IDLE_EXIT_SEC.toString())
                }
                val process = ProcessBuilder(cmd).start()
                val replies = LinkedBlockingQueue<String>()
                drain(process.inputStream.bufferedReader(), replies)
                // stderr MUST be drained continuously and separately: merging it into stdout would corrupt the
                // control channel, and leaving it undrained would block the worker once the pipe buffer fills.
                val stderr = StderrTail(process.errorStream.bufferedReader())
                val ready = replies.poll(START_TIMEOUT_SEC, TimeUnit.SECONDS)
                if (ready == null || !ready.startsWith(KotlincWorkerMain.READY)) {
                    // ART prints nothing when it cannot place the heap: it aborts, and all there is to see is the
                    // exit status (128 + SIGABRT). Say so, where "handshake failed (got EOF)" explained nothing.
                    val exit = runCatching { if (process.waitFor(2, TimeUnit.SECONDS)) process.exitValue() else null }.getOrNull()
                    val abortedAtStart = exit == SIGABRT_EXIT
                    if (abortedAtStart) onAborted()
                    log.warn(
                        "forked-kotlinc: worker handshake failed at ${xmxMb}MB (got '${ready ?: "nothing"}', " +
                            (if (abortedAtStart) "the VM aborted while starting, which is how Android's runtime refuses a heap it cannot place"
                            else "exit ${exit ?: "pending"}") + ")${stderr.suffix()}",
                    )
                    runCatching { process.destroyForcibly() }
                    stderr.stop()
                    return null
                }
                return Worker(process, xmxMb, replies, stderr, workRoot)
            }

            private fun drain(reader: BufferedReader, into: LinkedBlockingQueue<String>) {
                val t = Thread({
                    runCatching { while (true) into.put(reader.readLine() ?: break) }
                    into.put(EOF)                              // unblocks a caller waiting on a dead worker
                }, "kotlinc-worker-out")
                t.isDaemon = true
                t.start()
            }
        }
    }

    /** A worker that is still alive but did not reply within the command's timeout. */
    private class WorkerTimeout(message: String) : RuntimeException(message)

    /** A worker whose process ended while it held a command: a crash, the OS killing it, or an abort. */
    private class WorkerDied(message: String) : RuntimeException(message)

    /** Keeps the worker's stderr drained (so it can never block on a full pipe) and its tail for diagnostics. */
    private class StderrTail(reader: BufferedReader) {
        private val lines = ArrayDeque<String>()
        private val thread = Thread({
            runCatching {
                while (true) {
                    val line = reader.readLine() ?: break
                    synchronized(lines) {
                        lines.addLast(line)
                        if (lines.size > MAX_TAIL_LINES) lines.pollFirst()
                    }
                }
            }
        }, "kotlinc-worker-err").apply { isDaemon = true; start() }

        /** The recent stderr, formatted for a one-line log/exception message, or empty when there is none. */
        fun suffix(): String {
            val tail = synchronized(lines) { lines.toList() }
            return if (tail.isEmpty()) "" else "; worker stderr: ${tail.joinToString(" | ")}"
        }

        fun stop() {
            thread.interrupt()
        }
    }

    private companion object {
        const val MB = 1024L * 1024L
        const val MODE_INPROCESS = "inprocess"

        /** The compiler's own peak is well under this; the headroom is what the app heap cannot offer. */
        const val DEFAULT_XMX_MB = 1536
        /** A process ended by SIGABRT, as the shell and `Process.exitValue` report it. */
        const val SIGABRT_EXIT = 128 + 6
        const val MIN_XMX_MB = 768
        val FALLBACK_LADDER = listOf(2048, 1536, 1024, 768)

        /** The extra rungs a 2-3 GB device on Android 11 or older can back (see [ART_JIT_CRASHES] in startWorker). */
        val LOW_RAM_LADDER = listOf(512, 448, 384)

        /**
         * One worker by default. The win here is the warm environment, not parallelism, and a worker is
         * RESIDENT: a second one is another multi-hundred-MB working set held for the whole session, which on
         * a phone competes with the IDE it is meant to protect. Multi-module projects with independent
         * siblings can raise it.
         */
        const val DEFAULT_WORKERS = 1
        const val MAX_WORKERS = 3

        /** Cold VM boot plus the compiler class-load, measured at ~2s; generous for a slow device. */
        const val START_TIMEOUT_SEC = 180L

        /**
         * A ceiling on a single module's compile, so a wedged worker fails the module instead of the build. A
         * dead worker is noticed at once (its stdout reaches EOF), so this only bounds a live, silent one, and
         * it must sit well above a legitimately slow full compile of a large module on a low-end phone.
         */
        const val COMPILE_TIMEOUT_SEC = 3600L

        /**
         * A ceiling on the warm-up, a throwaway compile of one trivial file measured at ~2s. It holds the only
         * worker, so a build started meanwhile waits on it: a wedged warm-up must free the worker within
         * minutes, not after [COMPILE_TIMEOUT_SEC].
         */
        const val WARM_UP_TIMEOUT_SEC = 180L

        /** How long a compile waits for a busy pool before giving up and going in-process. */
        const val SLOT_WAIT_SEC = 900L

        const val SHUTDOWN_WAIT_SEC = 5L

        /** Returns a worker's heap to the device after a quiet session; the next compile starts a fresh one. */
        const val IDLE_EXIT_SEC = 600L

        /** One retry on a fresh worker before a call gives up and goes in-process. */
        const val ATTEMPTS = 2

        /** After this many worker failures (each already retried) the fork is abandoned for the session. */
        const val MAX_WORKER_FAILURES = 3

        const val MAX_TAIL_LINES = 40

        /** Pushed onto the reply queue when the worker's stdout reaches EOF, i.e. the process is gone. */
        const val EOF = "\u0000EOF"

        /**
         * Android 11 and older, whose ART JIT crashes in the Kotlin compiler's code (#1748). Play's 3.41.0 reports
         * were first all API 29, nearly all 32-bit; the next days added API 30 with the same signature
         * (HGraph::InlineInto under HInliner::TryInlinePolymorphicCall, jit-cache FirJavaFacadeKt.
         * convertJavaMethodToFir) on 64-bit Samsung and vivo devices. The releases before (API 26-28) share that JIT;
         * none of the reports are API 31 or newer.
         */
        val ART_JIT_CRASHES: Boolean = android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.R
    }
}
