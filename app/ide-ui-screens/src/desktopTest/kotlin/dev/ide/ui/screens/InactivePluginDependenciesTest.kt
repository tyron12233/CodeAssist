package dev.ide.ui.screens

import dev.ide.ui.backend.UiPluginInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A dependency that is installed but not enabled is not "missing", so it used to get no row and no error on
 * the dependent plugin's page (#1863). [inactivePluginDependencies] is what names it there.
 */
class InactivePluginDependenciesTest {

    private fun plugin(
        id: String,
        enabled: Boolean = true,
        needsConsent: Boolean = false,
        dependsOn: List<String> = emptyList(),
        optionalDependsOn: List<String> = emptyList(),
    ) = UiPluginInfo(
        id = id,
        name = id,
        version = "1.0.0",
        description = "",
        essential = false,
        enabled = enabled,
        dependsOn = dependsOn,
        needsConsent = needsConsent,
        optionalDependsOn = optionalDependsOn,
    )

    @Test
    fun turnedOffAndUnconsentedDependenciesAreInactive() {
        val dependent = plugin(
            "dependent",
            dependsOn = listOf("off", "pending", "running", "absent"),
            optionalDependsOn = listOf("off-optional", "running"),
        )
        val all = listOf(
            dependent,
            plugin("off", enabled = false),
            plugin("pending", enabled = false, needsConsent = true),
            plugin("running"),
            plugin("off-optional", enabled = false),
        )

        val (required, optional) = inactivePluginDependencies(dependent, all)

        assertEquals(listOf("off", "pending"), required.map { it.id })
        assertEquals(listOf("off-optional"), optional.map { it.id })
    }

    @Test
    fun runningAndAbsentDependenciesAreNotInactive() {
        val dependent = plugin("dependent", dependsOn = listOf("running", "absent"))
        val all = listOf(dependent, plugin("running"))

        val (required, optional) = inactivePluginDependencies(dependent, all)

        assertEquals(emptyList(), required)
        assertEquals(emptyList(), optional)
    }
}
