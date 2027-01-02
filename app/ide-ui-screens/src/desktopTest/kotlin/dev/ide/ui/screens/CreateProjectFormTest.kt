package dev.ide.ui.screens

import dev.ide.ui.StubBackend
import dev.ide.ui.backend.UiProjectResult
import dev.ide.ui.backend.UiProjectTemplate
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiTemplateParam
import dev.ide.ui.backend.UiTemplateSection
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Create-Project form keeps its decisions in [CreateProjectFormState]: which cards a template's
 * parameters go in, and what a create does when the picked Target SDK needs a platform the device lacks
 * (ask for the license if nobody accepted it, start the download, make the project).
 */
class CreateProjectFormTest {

    private fun option(level: Int, download: UiSdkPackage? = null) =
        UiTemplateParam.Choice.Option(level.toString(), "API $level · Android ${level - 20}", download)

    private fun platform(level: Int, licenseAccepted: Boolean) = UiSdkPackage(
        "platforms;android-$level", "Android SDK Platform $level", "PLATFORMS", 68L shl 20,
        installed = false, installable = true, license = "android-sdk-license", licenseAccepted = licenseAccepted,
    )

    private val language = UiTemplateParam.Choice(
        "language", "Language", listOf(UiTemplateParam.Choice.Option("java", "Java"), UiTemplateParam.Choice.Option("kotlin", "Kotlin")),
    )
    private val minSdk = UiTemplateParam.Choice("minSdk", "Minimum SDK", listOf(option(24), option(26)), 1)
    private val targetSdk = UiTemplateParam.Choice("targetSdk", "Target SDK", listOf(option(35), option(36)), 1)

    private val template = UiProjectTemplate(
        "android-app", "Android App", "An app.", "Android", "module.android", listOf(language, minSdk, targetSdk),
        sections = listOf(
            UiTemplateSection("Language", "Language of the starter source files.", listOf("language"), withProject = true),
            UiTemplateSection("Android versions", "Which versions the app runs on.", listOf("minSdk", "targetSdk"), scale = true),
        ),
    )

    /** Answers the lookup with API 37 added to the Target SDK, still to download unless [installed]. */
    private inner class Backend(
        private val installed: Boolean = false,
        private val licenseAccepted: Boolean = false,
    ) : StubBackend() {
        val calls = ArrayList<String>()
        var createdWith: Map<String, String>? = null

        override suspend fun templateParameters(templateId: String): List<UiTemplateParam> {
            val newest = option(37, if (installed) null else platform(37, licenseAccepted))
            val target = targetSdk.options + newest
            return listOf(language, minSdk, targetSdk.copy(options = target, defaultIndex = if (installed) target.lastIndex else 1))
        }

        override suspend fun sdkLicenseText(id: String): String = "terms"
        override suspend fun acceptSdkLicense(id: String) { calls += "accept $id" }
        override suspend fun installSdkPackage(path: String): String { calls += "install $path"; return "Downloading $path…" }
        override suspend fun createProject(templateId: String, args: Map<String, String>): UiProjectResult {
            calls += "create"
            createdWith = args
            return UiProjectResult(true, "Created")
        }
    }

    // ---- cards ----

    @Test
    fun parametersGoInTheCardsTheTemplateNames() {
        val cards = formCards(template.sections, template.parameters)

        assertEquals(listOf("Language", "Android versions"), cards.map { it.title })
        assertEquals(listOf(listOf("language"), listOf("minSdk", "targetSdk")), cards.map { c -> c.parameters.map { it.key } })
        assertEquals(listOf(false, true), cards.map { it.scale })
    }

    // ---- steps ----

    @Test
    fun theFirstStepNamesTheProjectAndEachOtherSectionIsAStep() {
        val steps = formSteps(template.sections, template.parameters)

        assertEquals(2, steps.size)
        assertTrue(steps[0].project)
        assertEquals(listOf("language"), steps[0].cards.flatMap { c -> c.parameters.map { it.key } }, "the language stays with the name")
        assertEquals("Android versions", steps[1].title)
        assertEquals(listOf("minSdk", "targetSdk"), steps[1].cards.single().parameters.map { it.key })
    }

    @Test
    fun aTemplateWithNoSectionsIsOneStepAndSoIsOneWithNoParameters() {
        val unsectioned = formSteps(emptyList(), template.parameters)
        assertEquals(1, unsectioned.size)
        assertEquals(3, unsectioned.single().cards.single().parameters.size, "what no section names stays on the first step")

        assertEquals(listOf(emptyList()), formSteps(emptyList(), emptyList()).map { it.cards })
    }

    @Test
    fun nextWalksTheStepsAndBackReturnsUntilTheFirst() = runTest {
        val state = CreateProjectFormState(Backend(), template, this)
        advanceUntilIdle()
        assertEquals(0, state.step)
        assertEquals(false, state.isLastStep)
        assertEquals(false, state.back(), "back on the first step is the screen's to handle")

        state.next()
        assertEquals(1, state.step)
        assertTrue(state.isLastStep)
        state.next()
        assertEquals(1, state.step, "there is no step past the last")

        assertTrue(state.back())
        assertEquals(0, state.step)
    }

    @Test
    fun aProjectWithNoNameDoesNotLeaveTheFirstStep() = runTest {
        val state = CreateProjectFormState(Backend(), template, this)
        advanceUntilIdle()

        state.updateName("  ")
        state.next()
        assertEquals(0, state.step)

        state.updateName("Demo")
        state.next()
        assertEquals(1, state.step)
    }

    @Test
    fun aParameterNoSectionNamesStillGetsACard() {
        val extra = UiTemplateParam.Toggle("tests", "Include tests")
        val cards = formCards(template.sections, template.parameters + extra)

        assertEquals(3, cards.size)
        assertNull(cards.last().title, "the form titles it itself")
        assertEquals(listOf("tests"), cards.last().parameters.map { it.key })
    }

    @Test
    fun aTemplateWithNoSectionsGetsOneCardAndOneWithNoParametersGetsNone() {
        assertEquals(listOf(listOf("language", "minSdk", "targetSdk")), formCards(emptyList(), template.parameters).map { c -> c.parameters.map { it.key } })
        assertEquals(emptyList(), formCards(template.sections, emptyList()))
    }

    @Test
    fun aSectionNamingNothingTheTemplateHasIsDroppedAndAParameterIsPlacedOnce() {
        val sections = listOf(
            UiTemplateSection("Ghost", null, listOf("nope")),
            UiTemplateSection("First", null, listOf("language")),
            UiTemplateSection("Again", null, listOf("language", "minSdk")),
        )
        val cards = formCards(sections, listOf(language, minSdk))

        assertEquals(listOf("First", "Again"), cards.map { it.title })
        assertEquals(listOf(listOf("language"), listOf("minSdk")), cards.map { c -> c.parameters.map { it.key } })
    }

    // ---- a platform to download ----

    @Test
    fun theLookupAddsLevelsWithoutMovingWhatIsPicked() = runTest {
        val state = CreateProjectFormState(Backend(), template, this)
        assertEquals(listOf("35", "36"), (state.parameters.last() as UiTemplateParam.Choice).options.map { it.value })

        advanceUntilIdle()

        assertEquals(listOf("35", "36", "37"), (state.parameters.last() as UiTemplateParam.Choice).options.map { it.value })
        assertEquals("36", state.paramValues["targetSdk"], "the user's level (or the default they saw) stays")
        assertTrue(state.downloads.isEmpty(), "nothing to fetch for a level that needs no download")
    }

    @Test
    fun aNewerLevelThatIsInstalledBecomesThePickedTargetUnlessTheUserPickedOne() = runTest {
        val untouched = CreateProjectFormState(Backend(installed = true), template, this)
        advanceUntilIdle()
        assertEquals("37", untouched.paramValues["targetSdk"], "the lookup's default, which the form had not shown yet")

        val picked = CreateProjectFormState(Backend(installed = true), template, this)
        picked.updateParam("targetSdk", "35")
        advanceUntilIdle()
        assertEquals("35", picked.paramValues["targetSdk"], "a choice made before the lookup answered is kept")
        assertEquals("26", picked.paramValues["minSdk"], "and the others keep their defaults")
    }

    @Test
    fun withNothingToDownloadCreateJustCreates() = runTest {
        val backend = Backend()
        val state = CreateProjectFormState(backend, template, this)
        advanceUntilIdle()
        var created = false

        state.create { created = true }
        advanceUntilIdle()

        assertEquals(listOf("create"), backend.calls)
        assertEquals("36", backend.createdWith?.get("targetSdk"))
        assertTrue(created)
    }

    @Test
    fun aLevelToDownloadAsksForItsLicenseThenDownloadsAndCreates() = runTest {
        val backend = Backend(licenseAccepted = false)
        val state = CreateProjectFormState(backend, template, this)
        advanceUntilIdle()
        state.updateParam("targetSdk", "37")
        assertEquals(listOf("platforms;android-37"), state.downloads.map { it.path })
        var created = false

        state.create { created = true }
        advanceUntilIdle()

        val prompt = assertNotNull(state.licensePrompt, "the license comes before anything is started")
        assertEquals("terms", prompt.text)
        assertTrue(backend.calls.isEmpty(), "nothing downloaded or created before the answer: ${backend.calls}")

        state.acceptLicense { created = true }
        advanceUntilIdle()

        assertNull(state.licensePrompt)
        assertEquals(listOf("accept android-sdk-license", "install platforms;android-37", "create"), backend.calls)
        assertEquals("37", backend.createdWith?.get("targetSdk"))
        assertTrue(created)
    }

    @Test
    fun decliningTheLicenseLeavesTheFormAsItWas() = runTest {
        val backend = Backend(licenseAccepted = false)
        val state = CreateProjectFormState(backend, template, this)
        advanceUntilIdle()
        state.updateParam("targetSdk", "37")

        state.create { }
        advanceUntilIdle()
        state.declineLicense()
        advanceUntilIdle()

        assertNull(state.licensePrompt)
        assertTrue(backend.calls.isEmpty(), "no download and no project: ${backend.calls}")
        assertEquals("37", state.paramValues["targetSdk"], "the choice is the user's to change")
        assertTrue(state.canCreate)
    }

    @Test
    fun anAcceptedLicenseIsNotAskedAgain() = runTest {
        val backend = Backend(licenseAccepted = true)
        val state = CreateProjectFormState(backend, template, this)
        advanceUntilIdle()
        state.updateParam("targetSdk", "37")

        state.create { }
        advanceUntilIdle()

        assertNull(state.licensePrompt)
        assertEquals(listOf("install platforms;android-37", "create"), backend.calls)
    }

    @Test
    fun anInstalledNewerLevelNeedsNoDownload() = runTest {
        val backend = Backend(installed = true)
        val state = CreateProjectFormState(backend, template, this)
        advanceUntilIdle()
        state.updateParam("targetSdk", "37")

        state.create { }
        advanceUntilIdle()

        assertTrue(state.downloads.isEmpty())
        assertEquals(listOf("create"), backend.calls)
        assertEquals("37", backend.createdWith?.get("targetSdk"))
    }
}
