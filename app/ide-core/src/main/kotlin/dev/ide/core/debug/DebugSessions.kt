package dev.ide.core.debug

import dev.ide.build.InterpretRunRequest
import dev.ide.debug.jdwp.Jdwp
import dev.ide.debug.jdwp.JdwpEvent
import dev.ide.debug.jdwp.JdwpVm
import dev.ide.debug.jdwp.LineTable
import dev.ide.debug.jdwp.LoadedClass
import dev.ide.debug.jdwp.Location
import dev.ide.debug.jdwp.MethodInfo
import dev.ide.debug.jdwp.StackFrame
import dev.ide.debug.jdwp.Value
import dev.ide.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.concurrent.thread

/**
 * A project's breakpoints and its debug session: what happens once a debugged program's VM is attached.
 *
 * Breakpoints are kept by file and line. When a session starts, the VM is asked to report each class it prepares
 * in a breakpoint file's package; a class whose source file and line table hold a breakpoint gets it installed
 * before it runs. A Breakpoint, a finished Step or an uncaught exception pauses the program and [state] carries the
 * paused thread's frames and the selected frame's variables; [resume], [step] and [pause] drive it from there.
 *
 * [sourceRoots] are the project's source folders, used to find the file a paused frame is in.
 */
class DebugSessions(private val sourceRoots: () -> List<Path>) {
    private val _breakpoints = MutableStateFlow<Set<Breakpoint>>(emptySet())
    val breakpoints: StateFlow<Set<Breakpoint>> = _breakpoints.asStateFlow()

    private val _state = MutableStateFlow(DebugState())
    val state: StateFlow<DebugState> = _state.asStateFlow()

    @Volatile
    private var session: Session? = null

    /** The attached VM, while a debug run is in progress. */
    val active: JdwpVm? get() = session?.vm

    /** Add a breakpoint at [line] of [path], or remove the one there. */
    fun toggleBreakpoint(path: String, line: Int) {
        val bp = Breakpoint(path, line)
        val adding = bp !in _breakpoints.value
        _breakpoints.update { if (adding) it + bp else it - bp }
        session?.let { s ->
            runCatching { synchronized(s) { if (adding) s.install(bp) else s.uninstall(bp) } }
                .onFailure { log.warn("breakpoint change failed", it) }
        }
    }

    /** Replace every breakpoint (restoring saved ones). */
    fun setBreakpoints(all: Set<Breakpoint>) {
        val old = _breakpoints.value
        _breakpoints.value = all
        session?.let { s ->
            synchronized(s) {
                (old - all).forEach { runCatching { s.uninstall(it) } }
                (all - old).forEach { runCatching { s.install(it) } }
            }
        }
    }

    /** [vm] is attached and still suspended at its start: set up the session and let the program run. */
    fun attached(vm: JdwpVm, request: InterpretRunRequest) {
        val s = Session(vm)
        session = s
        _state.value = DebugState(DebugStatus.Running)
        s.start()
    }

    fun detached(vm: JdwpVm) {
        val s = session ?: return
        if (s.vm !== vm) return
        session = null
        _state.value = DebugState(DebugStatus.Ended)
    }

    fun resume() = session?.command { it.resume() }

    /** One line, in [depth] ([Jdwp.STEP_OVER], [Jdwp.STEP_INTO] or [Jdwp.STEP_OUT]). */
    fun step(depth: Int) = session?.command { it.step(depth) }

    fun pause() = session?.command { it.pauseNow() }

    /** End the debugged program. */
    fun stop() = session?.command { runCatching { it.vm.exit(1) } }

    fun selectFrame(index: Int) = session?.command { it.select(index) }

    /** The fields of an object, or the elements of an array, a [DebugVariable.ref] names. */
    fun children(ref: Long): List<DebugVariable> = session?.let { s -> synchronized(s) { runCatching { s.values.children(ref) }.getOrDefault(emptyList()) } }.orEmpty()

    private inner class Session(val vm: JdwpVm) {
        val values = ValueFormatter(vm)
        private val prepared = HashMap<Long, Prepared>()
        private val installed = HashMap<Breakpoint, MutableList<Int>>()
        private val watchedPackages = HashSet<String>()
        private val methods = HashMap<Long, List<MethodInfo>>()
        private val lines = HashMap<Pair<Long, Long>, LineTable?>()
        private var pausedThread: Long? = null
        private var frames: List<StackFrame> = emptyList()
        private var stepRequest: Int? = null

        fun start() {
            synchronized(this) {
                _breakpoints.value.forEach { watchPackageOf(it) }
                vm.requestException(caught = false)
            }
            thread(name = "debug-events", isDaemon = true) { eventLoop() }
            // The one resume of the start-up suspension; the VmStart event that reports it is not resumed again.
            vm.resumeAll()
        }

        fun command(block: (Session) -> Unit) {
            runCatching { synchronized(this) { block(this) } }.onFailure { log.warn("debug command failed", it) }
        }

        private fun eventLoop() {
            while (true) {
                val set = vm.nextEvents(POLL_MS) ?: if (vm.isGone) break else continue
                var paused = false
                var died = false
                synchronized(this) {
                    for (event in set.events) {
                        when (event) {
                            is JdwpEvent.ClassPrepare -> onPrepared(event.loaded)
                            is JdwpEvent.Breakpoint -> if (!paused) { paused = true; pauseAt(event.thread, PauseReason.Breakpoint) }
                            is JdwpEvent.Step -> if (!paused) { paused = true; pauseAt(event.thread, PauseReason.Step) }
                            is JdwpEvent.Exception -> if (!paused) {
                                paused = true
                                pauseAt(event.thread, PauseReason.Exception, (event.exception as? Value.Object)?.let { values.exceptionText(it.id) })
                            }
                            is JdwpEvent.VmDeath -> died = true
                            else -> {}
                        }
                    }
                    if (!paused && !died && set.suspendPolicy != Jdwp.SUSPEND_NONE && set.events.none { it is JdwpEvent.VmStart }) {
                        runCatching { vm.resumeAll() }
                    }
                }
                if (died) break
            }
        }

        // ---- breakpoints ----

        fun install(bp: Breakpoint) {
            watchPackageOf(bp)
            val file = bp.path.substringAfterLast('/')
            val pkg = packageOf(bp.path)
            for (c in prepared.values) if (c.sourceFile == file && c.packagePath == pkg) installIn(c.loaded, bp)
        }

        fun uninstall(bp: Breakpoint) {
            installed.remove(bp)?.forEach { vm.clearRequest(Jdwp.EVENT_BREAKPOINT, it) }
        }

        private fun watchPackageOf(bp: Breakpoint) {
            val pkg = packageOf(bp.path)
            if (watchedPackages.add(pkg)) {
                vm.requestClassPrepare(if (pkg.isEmpty()) "*" else pkg.replace('/', '.') + ".*")
            }
        }

        private fun onPrepared(loaded: LoadedClass) {
            val name = loaded.signature.removePrefix("L").removeSuffix(";")
            val c = Prepared(loaded, vm.sourceFile(loaded.id), name.substringBeforeLast('/', ""))
            prepared[loaded.id] = c
            for (bp in _breakpoints.value) {
                if (bp.path.substringAfterLast('/') == c.sourceFile && packageOf(bp.path) == c.packagePath) installIn(loaded, bp)
            }
        }

        private fun installIn(loaded: LoadedClass, bp: Breakpoint) {
            for (m in methodsOf(loaded.id)) {
                val index = lineTableOf(loaded.id, m.id)?.firstCodeIndexOf(bp.line) ?: continue
                val id = vm.requestBreakpoint(Location(loaded.typeTag, loaded.id, m.id, index))
                installed.getOrPut(bp) { ArrayList() } += id
            }
        }

        // ---- pausing ----

        private fun pauseAt(thread: Long, reason: PauseReason, exception: String? = null) {
            stepRequest?.let { vm.clearRequest(Jdwp.EVENT_SINGLE_STEP, it) }
            stepRequest = null
            pausedThread = thread
            frames = vm.frames(thread)
            _state.value = DebugState(
                status = DebugStatus.Paused,
                reason = reason,
                threadName = runCatching { vm.threadName(thread) }.getOrNull(),
                frames = frames.map { describe(it.location) },
                selectedFrame = 0,
                variables = variablesOf(0),
                exception = exception,
            )
        }

        fun select(index: Int) {
            if (pausedThread == null || index !in frames.indices) return
            _state.update { it.copy(selectedFrame = index, variables = variablesOf(index)) }
        }

        fun resume() {
            if (pausedThread == null) return
            pausedThread = null
            _state.value = DebugState(DebugStatus.Running)
            vm.resumeAll()
        }

        fun step(depth: Int) {
            val thread = pausedThread ?: return
            stepRequest = vm.requestStep(thread, depth)
            pausedThread = null
            _state.value = DebugState(DebugStatus.Running)
            vm.resumeAll()
        }

        fun pauseNow() {
            if (pausedThread != null) return
            vm.suspendAll()
            val main = vm.allThreads().firstOrNull { runCatching { vm.threadName(it) }.getOrNull() == "main" }
                ?: vm.allThreads().firstOrNull() ?: return
            pauseAt(main, PauseReason.Pause)
        }

        private fun describe(at: Location): DebugFrame {
            val c = prepared[at.classId]
            val name = (c?.loaded?.signature ?: vm.signature(at.classId)).removePrefix("L").removeSuffix(";")
            val sourceFile = c?.sourceFile ?: vm.sourceFile(at.classId)
            val method = methodsOf(at.classId).firstOrNull { it.id == at.methodId }?.name ?: "?"
            val line = lineTableOf(at.classId, at.methodId)?.lineAt(at.codeIndex)
            val path = sourceFile?.let { locate(name.substringBeforeLast('/', ""), it) }
            return DebugFrame(name.replace('/', '.'), method, sourceFile, path, line)
        }

        private fun variablesOf(index: Int): List<DebugVariable> {
            val thread = pausedThread ?: return emptyList()
            val frame = frames.getOrNull(index) ?: return emptyList()
            val out = ArrayList<DebugVariable>()
            runCatching {
                val self = vm.thisObject(thread, frame.id)
                if (self is Value.Object) out += values.variable("this", self)
            }
            runCatching {
                val live = vm.variableTable(frame.location.classId, frame.location.methodId)
                    .filter { it.isLiveAt(frame.location.codeIndex) }
                    .sortedBy { it.slot }
                val got = vm.frameValues(thread, frame.id, live.map { it.slot to it.signature })
                live.zip(got).forEach { (v, value) -> out += values.variable(v.name, value, v.signature) }
            }
            return out
        }

        private fun methodsOf(type: Long): List<MethodInfo> = methods.getOrPut(type) { runCatching { vm.methods(type) }.getOrDefault(emptyList()) }

        private fun lineTableOf(type: Long, method: Long): LineTable? = lines.getOrPut(type to method) { vm.lineTable(type, method) }
    }

    private class Prepared(val loaded: LoadedClass, val sourceFile: String?, val packagePath: String)

    /** The `package` a source file declares, as a path (`com/acme`), or "" for the default package. */
    private fun packageOf(path: String): String = packageCache.getOrPut(path) {
        val text = runCatching { String(Files.readAllBytes(Paths.get(path))) }.getOrDefault("")
        PACKAGE.find(text)?.groupValues?.get(1)?.replace('.', '/').orEmpty()
    }
    private val packageCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The project file holding [sourceFile] in package [packagePath], if any. */
    private fun locate(packagePath: String, sourceFile: String): String? {
        val relative = if (packagePath.isEmpty()) sourceFile else "$packagePath/$sourceFile"
        for (root in runCatching(sourceRoots).getOrDefault(emptyList())) {
            val candidate = root.resolve(relative)
            if (Files.isRegularFile(candidate)) return candidate.toString()
        }
        return null
    }

    private companion object {
        val log = Log.logger("ide.debug")
        const val POLL_MS = 250L
        val PACKAGE = Regex("""(?m)^\s*package\s+([\w.]+)""")
    }
}
