package dev.ide.core.build

import dev.ide.ui.backend.BuildLogLine
import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.StepStatus
import dev.ide.ui.backend.UiLogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What `build_result` says about where a build's time went and why one failed before it started. */
class BuildTelemetryTest {

    private fun step(name: String, status: StepStatus) = BuildStepUi(name, status)

    @Test
    fun stepsAreTimedIntoPhases() {
        var t = 0L
        val timer = BuildPhaseTimer { t }
        timer.observe(listOf(step("compileKotlin", StepStatus.Running), step("dexBuilderDebug", StepStatus.Pending)))
        t = 1_500
        timer.observe(listOf(step("compileKotlin", StepStatus.Done), step("dexBuilderDebug", StepStatus.Running)))
        t = 4_000
        timer.observe(listOf(step("compileKotlin", StepStatus.Done), step("dexBuilderDebug", StepStatus.Done), step("mergeResources", StepStatus.UpToDate)))
        t = 4_200
        timer.observe(listOf(step("packageDebug", StepStatus.Running)))
        t = 5_000
        val props = timer.props()
        assertEquals("1500", props["phase_compile_ms"])
        assertEquals("2500", props["phase_dex_ms"])
        assertEquals("800", props["phase_package_ms"], "a step still running is closed at the end")
        assertNull(props["phase_resources_ms"], "a step never seen running counts as nothing")

        timer.reset()
        assertEquals(emptyMap(), timer.props(), "a new build starts from nothing")
    }

    @Test
    fun tasksFallIntoPhases() {
        val cases = mapOf(
            "app:compileKotlin" to "compile", "compileJava" to "compile", "kaptDebugKotlin" to "compile",
            "mergeExtDex" to "dex", "minifyReleaseWithR8" to "dex", "dexBuilderDebug" to "dex",
            "mergeResources" to "resources", "processManifest" to "resources", "generateRFile" to "resources",
            "compileDebugResources" to "resources", "packageApk" to "package", "signBundle" to "package",
            "mergeNativeLibs" to "package", "installDebug" to "run", "somethingElse" to "other",
        )
        for ((task, phase) in cases) assertEquals(phase, BuildPhaseTimer.phaseOf(task), task)
    }

    @Test
    fun preStartReasonIsReadFromOurOwnSentenceOnly() {
        fun log(msg: String) = listOf(BuildLogLine(msg, UiLogLevel.Error))
        assertEquals("unresolved_deps", PreStartFailure.reason(emptyList(), log("Can't build: 2 declared dependencies are unresolved.\n  • a:b:1 (app)")))
        assertEquals("no_sdk", PreStartFailure.reason(emptyList(), log("Android SDK not found.")))
        assertEquals("no_main", PreStartFailure.reason(emptyList(), log("No runnable main() found for app. Set one in Module Settings ▸ Run.")))
        assertEquals("start_error", PreStartFailure.reason(emptyList(), log("Couldn't start the build: boom")))
        assertEquals("other", PreStartFailure.reason(emptyList(), log("Something new")))
        assertEquals("unknown", PreStartFailure.reason(emptyList(), emptyList()))
        assertNull(PreStartFailure.reason(listOf(step("compileKotlin", StepStatus.Failed)), log("anything")), "a task ran: not a pre-start failure")
    }
}
