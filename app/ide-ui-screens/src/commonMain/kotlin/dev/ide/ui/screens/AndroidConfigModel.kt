package dev.ide.ui.screens

import dev.ide.ui.backend.UiConfigField
import dev.ide.ui.backend.UiFacetConfig

/**
 * An Android module's build configuration as the editor works on it: the `[android]` table of `module.toml`
 * given names and types.
 *
 * The backend hands the table over as a list of untyped fields ([UiFacetConfig]) and takes it back as a map
 * of the same keys. Editing those fields directly is what Module Settings used to do, and it meant a setting
 * existed on screen only if its key was already in the file, a build type was a row of anonymous switches, and
 * a `BuildConfig` constant was a line of Java typed into a text box. This model is the same data read once
 * into what it means, so each part gets an editor that knows what it is editing, and a part that is absent
 * from the file (no flavors yet, no constants yet) is still a place to add the first one.
 *
 * Immutable on purpose: the screen keeps the loaded value and the edited value, and "unsaved changes" is
 * their inequality. Keys this model does not interpret ([extra]: the build-feature switches, the KSP lists)
 * are carried through untouched, so saving cannot drop what another tab wrote.
 */
internal data class AndroidConfig(
    val namespace: String = "",
    val applicationId: String = "",
    val isApplication: Boolean = true,
    val compileSdk: Int = 0,
    val minSdk: Int = 0,
    val targetSdk: Int = 0,
    val versionCode: Int = 1,
    val versionName: String = "",
    val manifest: String = "",
    val constants: List<BuildConstant> = emptyList(),
    val placeholders: List<Placeholder> = emptyList(),
    val flavorDimensions: List<String> = emptyList(),
    val buildTypes: List<BuildTypeConfig> = emptyList(),
    val flavors: List<FlavorConfig> = emptyList(),
    val r8FullMode: Boolean = true,
    val coreLibraryDesugaring: Boolean = false,
    val nonTransitiveRClass: Boolean = false,
    val extra: Map<String, Any?> = emptyMap(),
) {
    /** The table the backend decodes: every key it always expects, and the optional ones only when set. */
    fun toValues(): Map<String, Any?> = buildMap {
        put("namespace", namespace.trim())
        applicationId.trim().takeIf { it.isNotEmpty() }?.let { put("applicationId", it) }
        put("compileSdk", compileSdk.toLong())
        put("minSdk", minSdk.toLong())
        put("targetSdk", targetSdk.toLong())
        put("manifest", manifest)
        put("versionCode", versionCode.toLong())
        put("versionName", versionName.trim())
        put("isApplication", isApplication)
        put(PLACEHOLDERS, placeholders.map { it.encode() })
        put(CONSTANTS, constants.map { it.encode() })
        if (flavorDimensions.isNotEmpty()) put("flavorDimensions", flavorDimensions)
        put("buildTypes", buildTypes.map { it.toValues() })
        if (flavors.isNotEmpty()) put("productFlavors", flavors.map { it.toValues() })
        if (!r8FullMode) put("r8FullMode", false)
        put("coreLibraryDesugaringEnabled", coreLibraryDesugaring)
        put("nonTransitiveRClass", nonTransitiveRClass)
        putAll(extra)
    }

    companion object {
        const val TABLE = "android"
        internal const val CONSTANTS = "buildConfigFields"
        internal const val PLACEHOLDERS = "manifestPlaceholders"

        private val KNOWN = setOf(
            "namespace", "applicationId", "compileSdk", "minSdk", "targetSdk", "manifest", "versionCode",
            "versionName", "isApplication", PLACEHOLDERS, CONSTANTS, "flavorDimensions", "buildTypes",
            "productFlavors", "r8FullMode", "coreLibraryDesugaringEnabled", "nonTransitiveRClass",
        )

        /** The config a module's `[android]` facet describes, or null when [facet] is some other table. */
        fun from(facet: UiFacetConfig): AndroidConfig? =
            if (facet.table == TABLE) fromValues(facet.fields.associate { it.key to it.rawValue() }) else null

        fun fromValues(v: Map<String, Any?>): AndroidConfig = AndroidConfig(
            namespace = v.string("namespace"),
            applicationId = v.string("applicationId"),
            isApplication = v["isApplication"] as? Boolean ?: true,
            compileSdk = v.int("compileSdk"),
            minSdk = v.int("minSdk"),
            targetSdk = v.int("targetSdk"),
            versionCode = v.int("versionCode", 1),
            versionName = v.string("versionName"),
            manifest = v.string("manifest"),
            constants = v.strings(CONSTANTS).mapNotNull(BuildConstant::decode),
            placeholders = v.strings(PLACEHOLDERS).mapNotNull(Placeholder::decode),
            flavorDimensions = v.strings("flavorDimensions"),
            buildTypes = v.tables("buildTypes").map(BuildTypeConfig::fromValues),
            flavors = v.tables("productFlavors").map(FlavorConfig::fromValues),
            r8FullMode = v["r8FullMode"] as? Boolean ?: true,
            coreLibraryDesugaring = v["coreLibraryDesugaringEnabled"] as? Boolean ?: false,
            nonTransitiveRClass = v["nonTransitiveRClass"] as? Boolean ?: false,
            extra = v.filterKeys { it !in KNOWN },
        )
    }
}

/** One build type (`debug`, `release`, or one the user added). */
internal data class BuildTypeConfig(
    val name: String,
    val debuggable: Boolean = false,
    val minifyEnabled: Boolean = false,
    val shrinkResources: Boolean = false,
    val proguardFiles: List<String> = emptyList(),
    val applicationIdSuffix: String = "",
    val versionNameSuffix: String = "",
    val constants: List<BuildConstant> = emptyList(),
    val placeholders: List<Placeholder> = emptyList(),
    val extra: Map<String, Any?> = emptyMap(),
) {
    /** `debug` and `release` are what every Android build assumes exist, so they are edited but never removed. */
    val builtIn: Boolean get() = name == "debug" || name == "release"

    fun toValues(): Map<String, Any?> = buildMap {
        put("name", name.trim())
        put("debuggable", debuggable)
        put("minifyEnabled", minifyEnabled)
        put("shrinkResources", shrinkResources)
        if (proguardFiles.isNotEmpty()) put("proguardFiles", proguardFiles)
        applicationIdSuffix.trim().takeIf { it.isNotEmpty() }?.let { put("applicationIdSuffix", it) }
        versionNameSuffix.trim().takeIf { it.isNotEmpty() }?.let { put("versionNameSuffix", it) }
        if (placeholders.isNotEmpty()) put(AndroidConfig.PLACEHOLDERS, placeholders.map { it.encode() })
        if (constants.isNotEmpty()) put(AndroidConfig.CONSTANTS, constants.map { it.encode() })
        putAll(extra)
    }

    companion object {
        private val KNOWN = setOf(
            "name", "debuggable", "minifyEnabled", "shrinkResources", "proguardFiles", "applicationIdSuffix",
            "versionNameSuffix", AndroidConfig.PLACEHOLDERS, AndroidConfig.CONSTANTS,
        )

        fun fromValues(v: Map<String, Any?>): BuildTypeConfig {
            val name = v.string("name").ifEmpty { "debug" }
            return BuildTypeConfig(
                name = name,
                debuggable = v["debuggable"] as? Boolean ?: (name == "debug"),
                minifyEnabled = v["minifyEnabled"] as? Boolean ?: false,
                shrinkResources = v["shrinkResources"] as? Boolean ?: false,
                proguardFiles = v.strings("proguardFiles"),
                applicationIdSuffix = v.string("applicationIdSuffix"),
                versionNameSuffix = v.string("versionNameSuffix"),
                constants = v.strings(AndroidConfig.CONSTANTS).mapNotNull(BuildConstant::decode),
                placeholders = v.strings(AndroidConfig.PLACEHOLDERS).mapNotNull(Placeholder::decode),
                extra = v.filterKeys { it !in KNOWN },
            )
        }
    }
}

/** One product flavor. [dimension] is blank while the module declares no dimensions. */
internal data class FlavorConfig(
    val name: String,
    val dimension: String = "",
    val applicationId: String = "",
    val applicationIdSuffix: String = "",
    val versionName: String = "",
    val constants: List<BuildConstant> = emptyList(),
    val placeholders: List<Placeholder> = emptyList(),
    val extra: Map<String, Any?> = emptyMap(),
) {
    fun toValues(): Map<String, Any?> = buildMap {
        put("name", name.trim())
        dimension.trim().takeIf { it.isNotEmpty() }?.let { put("dimension", it) }
        applicationId.trim().takeIf { it.isNotEmpty() }?.let { put("applicationId", it) }
        applicationIdSuffix.trim().takeIf { it.isNotEmpty() }?.let { put("applicationIdSuffix", it) }
        versionName.trim().takeIf { it.isNotEmpty() }?.let { put("versionName", it) }
        if (placeholders.isNotEmpty()) put(AndroidConfig.PLACEHOLDERS, placeholders.map { it.encode() })
        if (constants.isNotEmpty()) put(AndroidConfig.CONSTANTS, constants.map { it.encode() })
        putAll(extra)
    }

    companion object {
        private val KNOWN = setOf(
            "name", "dimension", "applicationId", "applicationIdSuffix", "versionName",
            AndroidConfig.PLACEHOLDERS, AndroidConfig.CONSTANTS,
        )

        fun fromValues(v: Map<String, Any?>): FlavorConfig = FlavorConfig(
            name = v.string("name"),
            dimension = v.string("dimension"),
            applicationId = v.string("applicationId"),
            applicationIdSuffix = v.string("applicationIdSuffix"),
            versionName = v.string("versionName"),
            constants = v.strings(AndroidConfig.CONSTANTS).mapNotNull(BuildConstant::decode),
            placeholders = v.strings(AndroidConfig.PLACEHOLDERS).mapNotNull(Placeholder::decode),
            extra = v.filterKeys { it !in KNOWN },
        )
    }
}

/** A `${key}` the manifest merger substitutes. */
internal data class Placeholder(val key: String, val value: String) {
    fun encode(): String = "${key.trim()}=$value"

    companion object {
        /** `key=value`, split at the first `=` only: a value may hold one. */
        fun decode(text: String): Placeholder? {
            val i = text.indexOf('=')
            return if (i <= 0) null else Placeholder(text.substring(0, i).trim(), text.substring(i + 1))
        }
    }
}

/**
 * A constant in the generated `BuildConfig` class. [value] is the Java expression exactly as the build writes
 * it after `=`, so a string keeps its quotes; [text] and [withText] are the same value as a person types it.
 */
internal data class BuildConstant(val type: String, val name: String, val value: String) {
    val kind: ConstantKind get() = ConstantKind.of(type)

    /** The stored form, which is also the line of Java the class gets: `String API_URL = "https://…"`. */
    fun encode(): String = "$type ${name.trim()} = $value"

    /** [value] as it is edited: a string without its quotes and escapes, anything else as written. */
    val text: String get() = if (kind == ConstantKind.STRING) unquote(value) else value

    /** This constant holding what was typed as [input], quoted and escaped when it is a string. */
    fun withText(input: String): BuildConstant =
        copy(value = if (kind == ConstantKind.STRING) quote(input) else input.trim())

    /** The same constant as another [kind], its value kept where the new type can still hold it. */
    fun withKind(kind: ConstantKind): BuildConstant {
        if (kind == this.kind) return this
        val typed = if (kind == ConstantKind.OTHER) this.copy(type = "") else copy(type = kind.javaType)
        val current = text
        return when (kind) {
            ConstantKind.STRING -> typed.copy(value = quote(current))
            ConstantKind.BOOLEAN -> typed.copy(value = if (current.trim() == "true") "true" else "false")
            ConstantKind.INT, ConstantKind.LONG ->
                typed.copy(value = current.trim().trimEnd('L', 'l').takeIf { it.toLongOrNull() != null }.orEmpty().ifEmpty { "0" }
                    .let { if (kind == ConstantKind.LONG) it + "L" else it })
            ConstantKind.FLOAT ->
                typed.copy(value = (current.trim().trimEnd('f', 'F').toFloatOrNull()?.toString() ?: "0.0") + "f")
            ConstantKind.OTHER -> typed.copy(value = value)
        }
    }

    companion object {
        private val FORM = Regex("""^\s*(\S+)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$""", RegexOption.DOT_MATCHES_ALL)

        /** The inverse of [encode]; null for text that is not `<type> <NAME> = <value>`. */
        fun decode(text: String): BuildConstant? =
            FORM.find(text)?.let { BuildConstant(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }

        /** A new constant of [kind] with that type's empty value, for the "add" sheet. */
        fun blank(kind: ConstantKind = ConstantKind.STRING): BuildConstant = BuildConstant(
            type = kind.javaType,
            name = "",
            value = when (kind) {
                ConstantKind.STRING -> "\"\""
                ConstantKind.BOOLEAN -> "false"
                ConstantKind.INT -> "0"
                ConstantKind.LONG -> "0L"
                ConstantKind.FLOAT -> "0.0f"
                ConstantKind.OTHER -> ""
            },
        )

        fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                else -> append(c)
            }
            append('"')
        }

        /** [s] without its surrounding quotes and escapes; text that is not a quoted literal comes back as is. */
        fun unquote(s: String): String {
            val t = s.trim()
            if (t.length < 2 || !t.startsWith('"') || !t.endsWith('"')) return t
            val body = t.substring(1, t.length - 1)
            return buildString {
                var i = 0
                while (i < body.length) {
                    val c = body[i]
                    if (c == '\\' && i + 1 < body.length) {
                        when (val n = body[i + 1]) {
                            'n' -> append('\n')
                            't' -> append('\t')
                            else -> append(n)
                        }
                        i += 2
                    } else {
                        append(c)
                        i++
                    }
                }
            }
        }
    }
}

/** The types the constant editor offers a control for; anything else is edited as a raw Java expression. */
internal enum class ConstantKind(val javaType: String) {
    STRING("String"), BOOLEAN("boolean"), INT("int"), LONG("long"), FLOAT("float"), OTHER("");

    companion object {
        fun of(type: String): ConstantKind = entries.firstOrNull { it != OTHER && it.javaType == type } ?: OTHER
    }
}

// ---- validation ---------------------------------------------------------------------------------------

/** What is wrong, as a code the screen turns into a sentence; [arg] is the name it is about, when there is one. */
internal enum class ConfigProblem(val blocksSave: Boolean = true) {
    NAMESPACE_INVALID, APPLICATION_ID_INVALID,
    MIN_ABOVE_TARGET, TARGET_ABOVE_COMPILE, MIN_ABOVE_COMPILE, SDK_MISSING,
    VERSION_CODE_RANGE, VERSION_NAME_EMPTY,
    BUILD_TYPE_NAME_INVALID, BUILD_TYPE_DUPLICATE, SHRINK_WITHOUT_MINIFY(blocksSave = false),
    FLAVOR_NAME_INVALID, FLAVOR_DUPLICATE, FLAVOR_NEEDS_DIMENSION, FLAVOR_NAME_IS_BUILD_TYPE,
    DIMENSION_UNUSED(blocksSave = false),
    CONSTANT_NAME_INVALID, CONSTANT_DUPLICATE, CONSTANT_VALUE_INVALID, CONSTANT_TYPE_EMPTY,
    PLACEHOLDER_KEY_INVALID, PLACEHOLDER_DUPLICATE,
}

/** Where a problem is, so the card or sheet that owns it can show it next to what it is about. */
internal enum class ConfigArea { IDENTITY, SDK, VERSION, BUILD_TYPES, FLAVORS, CONSTANTS, PLACEHOLDERS }

/**
 * One finding. [owner] names the build type or flavor it is inside (blank for the module's own defaults) and
 * [arg] the constant, placeholder, build type or flavor it is about.
 */
internal data class ConfigIssue(val problem: ConfigProblem, val area: ConfigArea, val owner: String = "", val arg: String = "")

internal object AndroidConfigRules {
    /** Google Play's ceiling for `versionCode`. */
    const val MAX_VERSION_CODE = 2_100_000_000

    // A Java package of at least two segments, each a Java identifier: what both the namespace and the
    // application id must be for the manifest and the generated `R` to be valid.
    private val PACKAGE = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")
    private val IDENTIFIER = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
    // A build type or flavor becomes part of task and folder names: a letter, then letters, digits or `_`.
    private val VARIANT_NAME = Regex("""[A-Za-z][A-Za-z0-9_]*""")
    private val PLACEHOLDER_KEY = Regex("""[A-Za-z0-9_.\-]+""")

    fun validate(c: AndroidConfig): List<ConfigIssue> = buildList {
        if (!PACKAGE.matches(c.namespace.trim())) add(ConfigIssue(ConfigProblem.NAMESPACE_INVALID, ConfigArea.IDENTITY))
        if (c.isApplication && c.applicationId.isNotBlank() && !PACKAGE.matches(c.applicationId.trim())) {
            add(ConfigIssue(ConfigProblem.APPLICATION_ID_INVALID, ConfigArea.IDENTITY))
        }

        if (c.minSdk <= 0 || c.targetSdk <= 0 || c.compileSdk <= 0) add(ConfigIssue(ConfigProblem.SDK_MISSING, ConfigArea.SDK))
        else {
            if (c.minSdk > c.targetSdk) add(ConfigIssue(ConfigProblem.MIN_ABOVE_TARGET, ConfigArea.SDK))
            if (c.targetSdk > c.compileSdk) add(ConfigIssue(ConfigProblem.TARGET_ABOVE_COMPILE, ConfigArea.SDK))
            // Only worth its own line when the pair above did not already imply it.
            if (c.minSdk > c.compileSdk && c.minSdk <= c.targetSdk) add(ConfigIssue(ConfigProblem.MIN_ABOVE_COMPILE, ConfigArea.SDK))
        }

        if (c.versionCode !in 1..MAX_VERSION_CODE) add(ConfigIssue(ConfigProblem.VERSION_CODE_RANGE, ConfigArea.VERSION))
        if (c.isApplication && c.versionName.isBlank()) add(ConfigIssue(ConfigProblem.VERSION_NAME_EMPTY, ConfigArea.VERSION))

        val typeNames = c.buildTypes.map { it.name.trim() }
        for (bt in c.buildTypes) {
            val name = bt.name.trim()
            if (!VARIANT_NAME.matches(name)) add(ConfigIssue(ConfigProblem.BUILD_TYPE_NAME_INVALID, ConfigArea.BUILD_TYPES, arg = name))
            else if (typeNames.count { it == name } > 1) add(ConfigIssue(ConfigProblem.BUILD_TYPE_DUPLICATE, ConfigArea.BUILD_TYPES, arg = name))
            if (bt.shrinkResources && !bt.minifyEnabled) add(ConfigIssue(ConfigProblem.SHRINK_WITHOUT_MINIFY, ConfigArea.BUILD_TYPES, arg = name))
            addAll(constantIssues(bt.constants, owner = name))
            addAll(placeholderIssues(bt.placeholders, owner = name))
        }

        val flavorNames = c.flavors.map { it.name.trim() }
        for (f in c.flavors) {
            val name = f.name.trim()
            when {
                !VARIANT_NAME.matches(name) -> add(ConfigIssue(ConfigProblem.FLAVOR_NAME_INVALID, ConfigArea.FLAVORS, arg = name))
                flavorNames.count { it == name } > 1 -> add(ConfigIssue(ConfigProblem.FLAVOR_DUPLICATE, ConfigArea.FLAVORS, arg = name))
                name in typeNames -> add(ConfigIssue(ConfigProblem.FLAVOR_NAME_IS_BUILD_TYPE, ConfigArea.FLAVORS, arg = name))
            }
            // With dimensions declared, a flavor outside all of them takes part in no variant.
            if (c.flavorDimensions.isNotEmpty() && f.dimension.trim() !in c.flavorDimensions) {
                add(ConfigIssue(ConfigProblem.FLAVOR_NEEDS_DIMENSION, ConfigArea.FLAVORS, arg = name))
            }
            addAll(constantIssues(f.constants, owner = name))
            addAll(placeholderIssues(f.placeholders, owner = name))
        }
        for (d in c.flavorDimensions) {
            if (c.flavors.none { it.dimension.trim() == d }) add(ConfigIssue(ConfigProblem.DIMENSION_UNUSED, ConfigArea.FLAVORS, arg = d))
        }

        addAll(constantIssues(c.constants, owner = ""))
        addAll(placeholderIssues(c.placeholders, owner = ""))
    }

    /** The problems of one constant on its own, for the sheet that edits it; [siblings] are the others beside it. */
    fun constantIssues(constant: BuildConstant, siblings: List<BuildConstant>): List<ConfigProblem> = buildList {
        val name = constant.name.trim()
        if (!IDENTIFIER.matches(name)) add(ConfigProblem.CONSTANT_NAME_INVALID)
        else if (siblings.any { it.name.trim() == name }) add(ConfigProblem.CONSTANT_DUPLICATE)
        if (constant.type.isBlank()) add(ConfigProblem.CONSTANT_TYPE_EMPTY)
        if (!valueFits(constant)) add(ConfigProblem.CONSTANT_VALUE_INVALID)
    }

    private fun constantIssues(constants: List<BuildConstant>, owner: String): List<ConfigIssue> =
        constants.flatMapIndexed { i, c ->
            constantIssues(c, constants.filterIndexed { j, _ -> j != i })
                .map { ConfigIssue(it, ConfigArea.CONSTANTS, owner = owner, arg = c.name.trim()) }
        }

    private fun placeholderIssues(placeholders: List<Placeholder>, owner: String): List<ConfigIssue> = buildList {
        val keys = placeholders.map { it.key.trim() }
        for (key in keys) {
            if (!PLACEHOLDER_KEY.matches(key)) add(ConfigIssue(ConfigProblem.PLACEHOLDER_KEY_INVALID, ConfigArea.PLACEHOLDERS, owner, key))
            else if (keys.count { it == key } > 1) add(ConfigIssue(ConfigProblem.PLACEHOLDER_DUPLICATE, ConfigArea.PLACEHOLDERS, owner, key))
        }
    }.distinct()

    /** Whether [c]'s value is something its type can hold. A raw expression only has to be there. */
    private fun valueFits(c: BuildConstant): Boolean {
        val v = c.value.trim()
        return when (c.kind) {
            ConstantKind.STRING -> v.length >= 2 && v.startsWith('"') && v.endsWith('"')
            ConstantKind.BOOLEAN -> v == "true" || v == "false"
            ConstantKind.INT -> v.toIntOrNull() != null
            ConstantKind.LONG -> v.trimEnd('L', 'l').toLongOrNull() != null
            ConstantKind.FLOAT -> v.trimEnd('f', 'F').toFloatOrNull() != null
            ConstantKind.OTHER -> v.isNotEmpty()
        }
    }

    /** A name a person typed (`api url`, `apiUrl`) as the constant it should be (`API_URL`). */
    fun suggestConstantName(typed: String): String =
        typed.trim()
            .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .replace(Regex("[^A-Za-z0-9]+"), "_")
            .trim('_')
            .uppercase()
            .let { if (it.firstOrNull()?.isDigit() == true) "_$it" else it }
}

// ---- Android versions -------------------------------------------------------------------------------

/** The Android release an API level is, for the SDK pickers ("24 · Android 7.0"). */
internal object AndroidVersions {
    private val NAMES = mapOf(
        21 to "5.0", 22 to "5.1", 23 to "6.0", 24 to "7.0", 25 to "7.1", 26 to "8.0", 27 to "8.1", 28 to "9",
        29 to "10", 30 to "11", 31 to "12", 32 to "12L", 33 to "13", 34 to "14", 35 to "15", 36 to "16", 37 to "17",
    )

    /** The oldest level the pickers offer: below it the on-device toolchain has nothing to build against. */
    const val OLDEST = 21

    /** The newest level the pickers know by name. A module already above it keeps its own level as a choice. */
    val NEWEST: Int = NAMES.keys.max()

    fun name(api: Int): String? = NAMES[api]

    /** The levels to offer for a field currently at [current], newest first. */
    fun choices(current: Int): List<Int> = ((OLDEST..NEWEST) + current).filter { it > 0 }.distinct().sortedDescending()
}

// ---- reading the untyped table ------------------------------------------------------------------------

/** A field's value as the backend's map would carry it. */
internal fun UiConfigField.rawValue(): Any? = when (this) {
    is UiConfigField.Text -> value
    is UiConfigField.Bool -> value
    is UiConfigField.Number -> value
    is UiConfigField.StringList -> values
    is UiConfigField.TableList -> rows.map { row -> row.associate { it.key to it.rawValue() } }
}

private fun Map<String, Any?>.string(key: String): String = this[key] as? String ?: ""

private fun Map<String, Any?>.int(key: String, default: Int = 0): Int = (this[key] as? Number)?.toInt() ?: default

private fun Map<String, Any?>.strings(key: String): List<String> = (this[key] as? List<*>)?.filterIsInstance<String>().orEmpty()

@Suppress("UNCHECKED_CAST")
private fun Map<String, Any?>.tables(key: String): List<Map<String, Any?>> =
    (this[key] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
