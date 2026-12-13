package dev.ide.core.build

import dev.ide.ui.backend.BuildLogLine
import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.StepStatus

/**
 * Why a build failed before any task ran (`prestart` on `build_result`).
 *
 * Those builds fail in no time with no task run, so `failure_kind` says only `no_diagnostic`: about 1,900 a week
 * on 3.54.1, a sixth of all failures, with nothing to say what stopped them. The message the user saw is one of
 * BuildService's own fixed pre-start sentences; this reads only which one it was, never the module names,
 * coordinates or exception text inside it.
 */
internal object PreStartFailure {
    private val REASONS = listOf(
        "unresolved" to "unresolved_deps",
        "Android SDK" to "no_sdk",
        "No runnable main()" to "no_main",
        "Nothing to run" to "nothing_to_run",
        "No module" to "no_module",
        "Instrumented tests" to "instrumented_tests",
        "cyclic task dependency" to "task_cycle",
        "Internal error" to "internal",
        "No Android package" to "internal",
        "Couldn't start the build" to "start_error",
    )

    /** The reason, or null when [steps] shows the build got as far as running a task. */
    fun reason(steps: List<BuildStepUi>, log: List<BuildLogLine>): String? {
        if (steps.isNotEmpty()) return null
        val text = log.lastOrNull()?.message ?: return "unknown"
        return REASONS.firstOrNull { (needle, _) -> needle in text }?.second ?: "other"
    }
}

/**
 * Time per build phase, from the step status changes a build streams (`phase_<name>_ms` on `build_result`).
 *
 * A build's total says how long, not where: the first build of a session takes about twice as long as later
 * ones, and a build in the `:build` process about twice as long as one in the IDE's own, and neither can be
 * explained without knowing which part grew. Steps are timed from when they are first seen running to when they
 * are first seen finished, on the IDE side for both kinds of build, so a step too short to be seen running
 * counts as nothing. Coarse groups by task name, so the event stays small and the names stay ours.
 */
internal class BuildPhaseTimer(private val now: () -> Long = System::currentTimeMillis) {
    private val started = HashMap<String, Long>()
    private val finished = HashSet<String>()
    private val phases = LinkedHashMap<String, Long>()

    /** A new build started: forget the last one. */
    fun reset() {
        started.clear()
        finished.clear()
        phases.clear()
    }

    /** One observed build state, while it runs. */
    fun observe(steps: List<BuildStepUi>) {
        val t = now()
        for (step in steps) {
            when (step.status) {
                StepStatus.Running -> started.putIfAbsent(step.name, t)
                StepStatus.Pending -> Unit
                else -> if (finished.add(step.name)) started[step.name]?.let { add(step.name, t - it) }
            }
        }
    }

    /** The phases so far, closing any step still running as of now. */
    fun props(): Map<String, String> {
        val t = now()
        for ((name, start) in started) if (name !in finished) add(name, t - start).also { finished += name }
        return phases.filterValues { it > 0 }.mapKeys { "phase_${it.key}_ms" }.mapValues { it.value.toString() }
    }

    private fun add(step: String, ms: Long) {
        val phase = phaseOf(step)
        phases[phase] = (phases[phase] ?: 0L) + ms.coerceAtLeast(0L)
    }

    internal companion object {
        /** The phase a task belongs to, by its name. */
        fun phaseOf(task: String): String {
            val t = task.substringAfterLast(':').lowercase()
            return when {
                "dex" in t || t.startsWith("r8") || t.startsWith("minify") || t.startsWith("desugar") -> "dex"
                t.startsWith("compile") && "resources" !in t || t.startsWith("kapt") || t.startsWith("ksp") ||
                    t.startsWith("transform") -> "compile"
                "resource" in t || "manifest" in t || t.startsWith("generate") || t.startsWith("link") ||
                    t.startsWith("aapt") || t.startsWith("process") -> "resources"
                t.startsWith("package") || t.startsWith("sign") || t.startsWith("zipalign") ||
                    t.startsWith("merge") || t.startsWith("jar") || t.startsWith("assemble") -> "package"
                t.startsWith("install") || t.startsWith("run") || t.startsWith("launch") -> "run"
                else -> "other"
            }
        }
    }
}
