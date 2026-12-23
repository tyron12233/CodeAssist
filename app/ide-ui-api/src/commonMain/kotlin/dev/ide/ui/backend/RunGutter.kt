package dev.ide.ui.backend

/**
 * The editor's run marks beside a `main`: what their action ids carry, and the Run row a mark's run becomes.
 *
 * A mark's action is a Run task id, prefixed ([ACTION_PREFIX]) so the editor starts it as a run rather than
 * dispatching it as a plugin action. Running one also makes it the Run button's task, as IntelliJ's temporary
 * configuration does, so the next Run (button or shortcut) starts the same `main` again.
 */
object RunGutter {
    /**
     * Prefixes a gutter mark's action id that is a Run task id: tapping it starts that run. Published to
     * plugins as `dev.ide.plugin.editor.GutterActions.RUN_TASK_PREFIX`, so the text cannot change.
     */
    const val ACTION_PREFIX = "ca.run:"

    /**
     * The id of the Run picker's "Current File" row, IntelliJ's entry of that name. It is not a task the build
     * knows: selected, Run starts whatever the focused editor's file runs ([currentFileTask]), so opening another
     * file with a `main` and pressing Run runs that one.
     */
    const val CURRENT_FILE = "currentFile"

    /** The Run picker's "Clean project" task: deletes the build output of every module so the next build
     *  starts from nothing. Namespaced so a build system's or plugin's own `clean` task keeps its id. */
    const val CLEAN_PROJECT = "ide.cleanProject"

    /** A Run task under the debugger: `debug:` in front of the Run task's own id without its `run:`. */
    private const val DEBUG_PREFIX = "debug:"

    /** A plugin's Run task under the debugger: this in front of the task's whole id. */
    private const val CONTRIBUTED_DEBUG_PREFIX = "debugTask:"

    /** Whether [taskId] runs a console program of the IDE's own (`run:<module>[:<class>]`), not a plugin's task. */
    fun isConsoleRun(taskId: String): Boolean = taskId.startsWith("run:")

    /** The Debug task for the Run task [runId] (`run:app` gives `debug:app`). */
    fun debugOf(runId: String): String =
        if (isConsoleRun(runId)) DEBUG_PREFIX + runId.removePrefix("run:") else CONTRIBUTED_DEBUG_PREFIX + runId

    fun isDebug(taskId: String): Boolean = taskId.startsWith(DEBUG_PREFIX) || taskId.startsWith(CONTRIBUTED_DEBUG_PREFIX)

    /** The Run task a Debug task debugs (`debug:app:Main` gives `run:app:Main`). */
    fun runOf(debugId: String): String =
        if (debugId.startsWith(CONTRIBUTED_DEBUG_PREFIX)) debugId.removePrefix(CONTRIBUTED_DEBUG_PREFIX)
        else "run:" + debugId.removePrefix(DEBUG_PREFIX)

    /** Whether [option] is the "Current File" row ([CURRENT_FILE]) rather than a task. */
    fun isCurrentFile(option: RunTaskOption?): Boolean = option?.id == CURRENT_FILE

    /**
     * The Run task "Current File" starts for a file whose run marks carry [actionIds], in line order: its first
     * mark's. That is the first `main` of a source file, and the whole class of a test file, whose class mark
     * sits above its tests'. Null for a file with nothing to run.
     */
    fun currentFileTask(actionIds: List<String?>): String? = actionIds.firstNotNullOfOrNull { id ->
        when {
            id == null -> null
            id.startsWith(ACTION_PREFIX) -> id.removePrefix(ACTION_PREFIX)
            id.startsWith(TestOutput.GUTTER_ACTION_PREFIX) -> id.removePrefix(TestOutput.GUTTER_ACTION_PREFIX)
            else -> null
        }
    }

    /**
     * Whether [option] is only a placeholder for a task this object knows nothing about: one a plugin's
     * provider lists, whose label is the provider's to give.
     */
    fun isUnnamed(option: RunTaskOption): Boolean = option.label == option.id

    /** The Run task that launches [mainClass] (a binary class name) of console module [module]. */
    fun mainTaskId(module: String, mainClass: String): String = "run:$module:$mainClass"

    /** The class [mainTaskId] names, or null for any other task (a module's default `run:<module>` among them). */
    fun mainClassOf(taskId: String): String? =
        taskId.takeIf { it.startsWith("run:") }?.removePrefix("run:")?.substringAfter(':', "")?.takeIf { it.isNotEmpty() }

    /**
     * Whether [selected], the remembered Run task, still belongs to this project when the picker's [listed] tasks
     * do not include it. Listed, it plainly does. Not listed, it is a gutter run (a `main`, a test) of one of the
     * project's modules, which the picker never lists, or a leftover: a task remembered for an earlier project at
     * the same path (`androidRun:app:debug` in what is now a Dart project), whose Run would only fail. Every task
     * id is `<kind>:<module>[:...]`, so the test is whether its module is one the listed tasks are for.
     */
    fun stillApplies(selected: RunTaskOption, listed: List<RunTaskOption>): Boolean {
        if (listed.any { it.id == selected.id }) return true
        val modules = listed.mapNotNullTo(HashSet()) { moduleOf(it.id) }
        return moduleOf(selected.id)?.let { it in modules } ?: false
    }

    /** The module in a task id of the form `<kind>:<module>[:...]`. */
    fun moduleOf(taskId: String): String? =
        taskId.removePrefix(CONTRIBUTED_DEBUG_PREFIX).substringAfter(':', "").substringBefore(':').substringBefore('\n').takeIf { it.isNotEmpty() }

    /**
     * The Run row for [taskId] started from a gutter mark (a `main` or a test), when the Run picker does not list
     * it: labelled after what it runs, the way IntelliJ names a temporary configuration (`MainKt`, `FooTest`,
     * `FooTest.bar`).
     */
    fun option(taskId: String): RunTaskOption {
        mainClassOf(taskId)?.let { return RunTaskOption(taskId, "Run ${simpleName(it)}", "run") }
        val (module, targets) = TestOutput.parseTaskId(taskId) ?: return RunTaskOption(taskId, taskId, "run")
        val label = when {
            targets.isEmpty() -> "Test $module"
            targets.size > 1 -> "${targets.size} tests in $module"
            else -> targets.single().let { t ->
                val cls = simpleName(t.substringBefore('#'))
                if ('#' in t) "$cls.${t.substringAfter('#')}" else cls
            }
        }
        return RunTaskOption(taskId, label, "test")
    }

    private fun simpleName(binary: String) = binary.substringAfterLast('.').substringAfterLast('$')
}
