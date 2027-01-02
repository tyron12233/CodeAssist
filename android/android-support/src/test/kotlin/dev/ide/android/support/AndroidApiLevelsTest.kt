package dev.ide.android.support

import dev.ide.android.support.templates.AndroidAppTemplate
import dev.ide.android.support.templates.AndroidTemplateSupport
import dev.ide.android.support.templates.JetpackComposeAppTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The API levels the IDE offers, and the defaults derived from them.
 *
 * These had drifted: the pickers, a new module's starter facet, and the Gradle import fallback all sat at API
 * 34 (Android 14) while Android 16 was current. That is not cosmetic. A modern AndroidX AAR declares a
 * `minCompileSdk` in its metadata and `CheckAarMetadataTask` fails the build when the module's compileSdk is
 * below it, so a stale default makes ordinary dependencies unusable. The point of these tests is that the
 * three defaults move together the next time the level is raised.
 */
class AndroidApiLevelsTest {

    @Test fun latestIsTheNewestOfferedLevel() {
        assertEquals(AndroidApiLevels.LEVELS.last().api, AndroidApiLevels.LATEST)
        assertEquals(AndroidApiLevels.LEVELS.map { it.api }.sorted(), AndroidApiLevels.LEVELS.map { it.api })
    }

    @Test fun everyDefaultTracksTheLatestLevel() {
        assertEquals(AndroidApiLevels.LATEST, AndroidModuleType.DEFAULT_COMPILE_SDK, "a new module's facet")
        assertEquals(AndroidApiLevels.LATEST, AndroidTemplateSupport.COMPILE_SDK, "the built-in templates")
    }

    @Test fun theDefaultTargetIsNeverAboveWhatTheModuleCompilesAgainst() {
        // compileSdk < targetSdk is the one combination that is always wrong: the app declares behaviour it
        // was not built against. The picker's default has to stay at or below the compile level.
        val defaultTarget = AndroidApiLevels.TARGET_SDK_LEVELS[AndroidTemplateSupport.targetSdkParam.defaultIndex]
        assertTrue(
            defaultTarget.api <= AndroidTemplateSupport.COMPILE_SDK,
            "default targetSdk ${defaultTarget.api} exceeds compileSdk ${AndroidTemplateSupport.COMPILE_SDK}",
        )
        assertEquals(AndroidApiLevels.LATEST, defaultTarget.api, "a new app should target the newest level")
    }

    @Test fun thePickersOfferTheCatalogAndDefaultToARealOption() {
        val min = AndroidTemplateSupport.minSdkParam
        assertEquals(AndroidApiLevels.MIN_SDK_LEVELS.map { it.api.toString() }, min.options.map { it.value })
        assertEquals(AndroidApiLevels.DEFAULT_MIN_SDK.toString(), min.options[min.defaultIndex].value)

        val target = AndroidTemplateSupport.targetSdkParam
        assertEquals(AndroidApiLevels.TARGET_SDK_LEVELS.map { it.api.toString() }, target.options.map { it.value })
        assertTrue(target.options.map { it.value }.containsAll(listOf("34", "35", "36")), "the recent levels")
        assertTrue(target.defaultIndex in target.options.indices)
    }

    @Test fun levelsAreLabelledByTheirAndroidRelease() {
        assertEquals("API 36 · Android 16", AndroidApiLevels.label(36))
        assertEquals("API 21 · Android 5.0", AndroidApiLevels.label(21))
        // A level the table doesn't name (a preview, or one a project set by hand) still formats.
        assertEquals("API 99", AndroidApiLevels.label(99))
    }

    @Test fun aLevelNewerThanTheBundledPlatformIsNamedButNotInTheFixedList() {
        // Android 17 is offered to a new project only when its platform is installed or can be downloaded, so
        // it has a name without being one of the levels every install lists.
        assertEquals("API 37 · Android 17", AndroidApiLevels.label(37))
        assertTrue(AndroidApiLevels.LEVELS.none { it.api > AndroidApiLevels.LATEST })
    }

    @Test fun onlyPlatformsNewerThanTheBundledOneAddTargetLevels() {
        val latest = AndroidApiLevels.LATEST
        assertEquals(
            listOf(latest + 1, latest + 2),
            AndroidApiLevels.newerTargetLevels(listOf(latest + 2, 21, latest, latest + 1, latest + 1)),
        )
        assertEquals(emptyList(), AndroidApiLevels.newerTargetLevels(listOf(26, latest)))
    }

    @Test fun aModuleCompilesAgainstANewerTargetAndNeverBelowTheBundledPlatform() {
        val latest = AndroidApiLevels.LATEST
        assertEquals(latest + 1, AndroidTemplateSupport.compileSdkFor(latest + 1))
        assertEquals(latest, AndroidTemplateSupport.compileSdkFor(latest))
        assertEquals(latest, AndroidTemplateSupport.compileSdkFor(30), "an older target still compiles against the newest platform")
    }

    @Test fun theFormsCardsNameParametersTheTemplatesHave() {
        for (template in listOf(AndroidAppTemplate, JetpackComposeAppTemplate)) {
            val keys = template.parameters().map { it.key }.toSet()
            val named = template.sections().flatMap { it.parameters }
            assertTrue(keys.all { it in named }, "${template.id.value}: every parameter has a card, $keys vs $named")
            assertTrue(named.all { it in keys }, "${template.id.value}: no card names a parameter it lacks, $named vs $keys")
        }
        assertEquals(AndroidApiLevels.TARGET_SDK_PARAMETER, AndroidTemplateSupport.targetSdkParam.key)
    }
}
