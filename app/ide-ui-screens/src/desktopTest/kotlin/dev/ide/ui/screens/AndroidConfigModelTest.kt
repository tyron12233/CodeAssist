package dev.ide.ui.screens

import dev.ide.ui.backend.UiConfigField
import dev.ide.ui.backend.UiFacetConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The typed reading of an Android module's `[android]` table: it has to give back exactly the table it was
 * given (so opening Module Settings and saving changes nothing it did not edit), and say what is wrong with a
 * configuration before the build does.
 */
class AndroidConfigModelTest {

    /** A table as `AndroidFacetCodec` encodes it, with a flavor, constants at each layer and keys this model ignores. */
    private val table: Map<String, Any?> = linkedMapOf(
        "namespace" to "com.example.app",
        "applicationId" to "com.example.app",
        "compileSdk" to 36L, "minSdk" to 24L, "targetSdk" to 36L,
        "manifest" to "src/main/AndroidManifest.xml",
        "versionCode" to 7L, "versionName" to "1.4.0",
        "isApplication" to true,
        "manifestPlaceholders" to listOf("mapsKey=abc=def"),
        "buildConfigFields" to listOf("String API_URL = \"https://api.example.com\"", "boolean LOGS = true"),
        "flavorDimensions" to listOf("tier"),
        "buildTypes" to listOf(
            mapOf("name" to "debug", "debuggable" to true, "minifyEnabled" to false, "shrinkResources" to false),
            mapOf(
                "name" to "release", "debuggable" to false, "minifyEnabled" to true, "shrinkResources" to true,
                "proguardFiles" to listOf("proguard-rules.pro"), "signingConfig" to "upload",
                "buildConfigFields" to listOf("boolean LOGS = false"),
            ),
        ),
        "productFlavors" to listOf(
            mapOf("name" to "free", "dimension" to "tier", "applicationIdSuffix" to ".free"),
        ),
        "coreLibraryDesugaringEnabled" to false,
        "nonTransitiveRClass" to true,
        "viewBinding" to true,
        "kspProcessors" to listOf("room"),
    )

    @Test
    fun aTableComesBackAsItWentIn() {
        assertEquals(table, AndroidConfig.fromValues(table).toValues())
    }

    @Test
    fun whatTheModelDoesNotInterpretIsCarriedThrough() {
        val config = AndroidConfig.fromValues(table)
        assertEquals(mapOf("viewBinding" to true, "kspProcessors" to listOf("room")), config.extra)
        // The signing assignment belongs to the Signing controls, which write it themselves.
        assertEquals(mapOf("signingConfig" to "upload"), config.buildTypes.single { it.name == "release" }.extra)
        val edited = config.copy(versionCode = 8).toValues()
        assertEquals(true, edited["viewBinding"])
        assertEquals(8L, edited["versionCode"])
    }

    @Test
    fun readsTheBackendsFieldList() {
        val facet = UiFacetConfig(
            "android", "Android",
            listOf(
                UiConfigField.Text("namespace", "Namespace", "com.example.app"),
                UiConfigField.Number("minSdk", "Min Sdk", 24),
                UiConfigField.Bool("isApplication", "Is Application", false),
                UiConfigField.StringList("buildConfigFields", "Build Config Fields", listOf("int RETRIES = 3")),
                UiConfigField.TableList(
                    "buildTypes", "Build Types",
                    listOf(listOf(UiConfigField.Text("name", "Name", "debug"), UiConfigField.Bool("debuggable", "Debuggable", true))),
                ),
            ),
        )
        val config = AndroidConfig.from(facet)!!
        assertEquals(24, config.minSdk)
        assertFalse(config.isApplication)
        assertEquals(BuildConstant("int", "RETRIES", "3"), config.constants.single())
        assertEquals("debug", config.buildTypes.single().name)
        assertNull(AndroidConfig.from(facet.copy(table = "kmp")))
    }

    @Test
    fun aSettingAbsentFromTheFileIsStillSomewhereToAddTheFirstOne() {
        val bare = AndroidConfig.fromValues(mapOf("namespace" to "com.example.app", "buildTypes" to emptyList<Any>()))
        assertEquals(emptyList(), bare.flavors)
        val withFlavor = bare.copy(flavorDimensions = listOf("tier"), flavors = listOf(FlavorConfig("paid", "tier")))
        assertEquals(listOf(mapOf("name" to "paid", "dimension" to "tier")), withFlavor.toValues()["productFlavors"])
    }

    // ---- constants ----

    @Test
    fun aStringConstantIsTypedWithoutItsQuotes() {
        val c = BuildConstant.decode("String GREETING = \"say \\\"hi\\\"\"")!!
        assertEquals(ConstantKind.STRING, c.kind)
        assertEquals("say \"hi\"", c.text)
        assertEquals("\"it's a \\\\ path\"", c.withText("it's a \\ path").value)
        assertEquals("String GREETING = \"new\"", c.withText("new").encode())
    }

    @Test
    fun changingATypeKeepsTheValueWhereItStillFits() {
        val n = BuildConstant("int", "RETRIES", "3")
        assertEquals("3L", n.withKind(ConstantKind.LONG).value)
        assertEquals("\"3\"", n.withKind(ConstantKind.STRING).value)
        assertEquals("false", n.withKind(ConstantKind.BOOLEAN).value)
        assertEquals("true", BuildConstant("String", "ON", "\"true\"").withKind(ConstantKind.BOOLEAN).value)
        assertEquals("0", BuildConstant("String", "N", "\"abc\"").withKind(ConstantKind.INT).value)
        // An expression of a type the editor has no control for is left exactly as written.
        val other = BuildConstant("java.util.List<String>", "HOSTS", "java.util.Arrays.asList(\"a\")")
        assertEquals(ConstantKind.OTHER, other.kind)
        assertEquals(other.value, other.text)
    }

    @Test
    fun aPlaceholderValueMayHoldAnEqualsSign() {
        val p = Placeholder.decode("mapsKey=abc=def")!!
        assertEquals(Placeholder("mapsKey", "abc=def"), p)
        assertEquals("mapsKey=abc=def", p.encode())
        assertNull(Placeholder.decode("=novalue"))
    }

    @Test
    fun suggestsAConstantNameFromWhatWasTyped() {
        assertEquals("API_URL", AndroidConfigRules.suggestConstantName("apiUrl"))
        assertEquals("API_URL", AndroidConfigRules.suggestConstantName("api url"))
        assertEquals("_2FA_ON", AndroidConfigRules.suggestConstantName("2fa-on"))
    }

    // ---- rules ----

    private fun problems(c: AndroidConfig) = AndroidConfigRules.validate(c).map { it.problem }

    @Test
    fun aValidConfigurationHasNothingToReport() {
        assertEquals(emptyList(), problems(AndroidConfig.fromValues(table)))
    }

    @Test
    fun sdkLevelsMustAscend() {
        val c = AndroidConfig.fromValues(table)
        assertEquals(listOf(ConfigProblem.MIN_ABOVE_TARGET), problems(c.copy(minSdk = 37, compileSdk = 37)))
        assertEquals(listOf(ConfigProblem.TARGET_ABOVE_COMPILE), problems(c.copy(compileSdk = 35)))
        assertEquals(listOf(ConfigProblem.SDK_MISSING), problems(c.copy(minSdk = 0)))
    }

    @Test
    fun identityAndVersionAreChecked() {
        val c = AndroidConfig.fromValues(table)
        assertEquals(listOf(ConfigProblem.NAMESPACE_INVALID), problems(c.copy(namespace = "app")))
        assertEquals(listOf(ConfigProblem.APPLICATION_ID_INVALID), problems(c.copy(applicationId = "com.example.my-app")))
        // A library has no application id to be wrong, and no version name to be missing.
        assertEquals(emptyList(), problems(c.copy(isApplication = false, applicationId = "x", versionName = "")))
        assertEquals(listOf(ConfigProblem.VERSION_CODE_RANGE), problems(c.copy(versionCode = 0)))
        assertEquals(listOf(ConfigProblem.VERSION_NAME_EMPTY), problems(c.copy(versionName = " ")))
    }

    @Test
    fun buildTypesAndFlavorsAreChecked() {
        val c = AndroidConfig.fromValues(table)
        val debug = c.buildTypes.first()
        assertEquals(listOf(ConfigProblem.BUILD_TYPE_DUPLICATE, ConfigProblem.BUILD_TYPE_DUPLICATE), problems(c.copy(buildTypes = c.buildTypes + debug)))
        assertEquals(listOf(ConfigProblem.BUILD_TYPE_NAME_INVALID), problems(c.copy(buildTypes = c.buildTypes + debug.copy(name = "qa build"))))
        val shrinkOnly = AndroidConfigRules.validate(c.copy(buildTypes = listOf(debug.copy(shrinkResources = true)))).single()
        assertEquals(ConfigProblem.SHRINK_WITHOUT_MINIFY, shrinkOnly.problem)
        assertFalse(shrinkOnly.problem.blocksSave, "a switch that does nothing is worth saying, not worth blocking a save for")

        assertEquals(listOf(ConfigProblem.FLAVOR_NEEDS_DIMENSION), problems(c.copy(flavors = c.flavors + FlavorConfig("paid"))))
        assertEquals(listOf(ConfigProblem.FLAVOR_NAME_IS_BUILD_TYPE), problems(c.copy(flavors = c.flavors + FlavorConfig("release", "tier"))))
        assertEquals(listOf(ConfigProblem.DIMENSION_UNUSED), problems(c.copy(flavorDimensions = listOf("tier", "region"))))
    }

    @Test
    fun constantsAndPlaceholdersAreCheckedWhereTheyLive() {
        val c = AndroidConfig.fromValues(table)
        val bad = c.copy(constants = c.constants + BuildConstant("int", "retries count", "three"))
        assertEquals(setOf(ConfigProblem.CONSTANT_NAME_INVALID, ConfigProblem.CONSTANT_VALUE_INVALID), problems(bad).toSet())

        // The same name twice in one layer is a duplicate; in two layers it is an override, which is the point.
        val dup = c.copy(constants = c.constants + BuildConstant("boolean", "LOGS", "false"))
        assertTrue(problems(dup).all { it == ConfigProblem.CONSTANT_DUPLICATE } && problems(dup).isNotEmpty())
        assertEquals(emptyList(), problems(c), "release overriding LOGS is not a duplicate")

        val inRelease = AndroidConfigRules.validate(
            c.copy(buildTypes = c.buildTypes.map { if (it.name == "release") it.copy(constants = listOf(BuildConstant("String", "X", "nope"))) else it }),
        ).single()
        assertEquals("release", inRelease.owner)
        assertEquals(ConfigArea.CONSTANTS, inRelease.area)

        assertEquals(listOf(ConfigProblem.PLACEHOLDER_DUPLICATE), problems(c.copy(placeholders = c.placeholders + Placeholder("mapsKey", "x"))))
        assertEquals(listOf(ConfigProblem.PLACEHOLDER_KEY_INVALID), problems(c.copy(placeholders = listOf(Placeholder("maps key", "x")))))
    }
}
