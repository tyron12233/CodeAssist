package dev.ide.android.support

import dev.ide.model.FacetCodec

/**
 * Round-trips [AndroidFacet] through the `[android]` table of `module.toml`. Persistence stores a facet
 * as `(tomlTable, values)` and the loader reconstructs `values` straight from the parsed TOML, so the
 * map this [encode]s must use only TOML-native shapes — String, Long, Boolean, lists, and inline tables
 * (maps). In particular integers go out as [Long] (TOML's only integer) so an in-memory facet and the
 * same facet saved-then-reloaded compare structurally equal. Build types and product flavors are stored
 * as arrays of inline tables under `buildTypes`/`productFlavors`; optional fields are omitted when unset
 * so the encoded map matches what the loader produces (absent keys, not nulls).
 */
object AndroidFacetCodec : FacetCodec<AndroidFacet> {
    override val key get() = AndroidFacet.KEY
    override val tomlTable = "android"

    override fun encode(facet: AndroidFacet): Map<String, Any?> = buildMap {
        put("namespace", facet.namespace)
        facet.applicationId?.let { put("applicationId", it) }
        put("compileSdk", facet.compileSdk.toLong())
        put("minSdk", facet.minSdk.toLong())
        put("targetSdk", facet.targetSdk.toLong())
        put("manifest", facet.manifest)
        put("versionCode", facet.versionCode.toLong())
        put("versionName", facet.versionName)
        put("isApplication", facet.isApplication)
        // Always emitted, even empty (like a build type's shrinkResources): the Module Settings tab derives its
        // editable fields from this map, and a key that appears only once it has a value would leave a module
        // with no placeholders yet no field to add the first one in.
        put(PLACEHOLDERS_KEY, encodePlaceholders(facet.manifestPlaceholders))
        // Always emitted, for the same reason: the tab needs the key to offer the first field.
        put(BUILD_CONFIG_FIELDS_KEY, facet.buildConfigFields.map { it.encode() })
        if (facet.flavorDimensions.isNotEmpty()) put("flavorDimensions", facet.flavorDimensions)
        put("buildTypes", facet.buildTypes.map { encodeBuildType(it) })
        if (facet.productFlavors.isNotEmpty()) put("productFlavors", facet.productFlavors.map { encodeFlavor(it) })
        // Emit the R8/D8 knobs only when non-default so the encoded map matches a default-valued reload.
        if (!facet.r8FullMode) put("r8FullMode", false)
        // Always written, like nonTransitiveRClass below: Module Settings derives its switches from this map, so a
        // key written only when on left a module with it off no switch to turn it on with.
        put("coreLibraryDesugaringEnabled", facet.coreLibraryDesugaringEnabled)
        // Always written, like AGP's `android.nonTransitiveRClass`: the module settings then show the switch, and
        // which way a module builds its R classes is stated rather than implied by the absence of a key.
        put("nonTransitiveRClass", facet.nonTransitiveRClass)
        // buildFeatures: flatten the on flags into the `[android]` table (off ⇒ absent), like the knobs above.
        if (facet.buildFeatures.viewBinding) put("viewBinding", true)
        if (facet.buildFeatures.compose) put("compose", true)
        if (facet.buildFeatures.parcelize) put("parcelize", true)
        if (facet.buildFeatures.serialization) put("serialization", true)
        // On by default, so only the opt-out is written.
        if (!facet.buildFeatures.buildConfig) put("buildConfig", false)
        // Enabled KSP processors (sorted for a deterministic encode); absent when none are on.
        if (facet.buildFeatures.kspProcessors.isNotEmpty()) put("kspProcessors", facet.buildFeatures.kspProcessors.sorted())
        // Runtime-version mismatches the user accepted ("build anyway"): persisted so the build process, which
        // reloads this facet, keeps honouring the choice instead of refusing to generate again.
        if (facet.buildFeatures.kspRuntimeMismatchAccepted.isNotEmpty())
            put("kspRuntimeMismatchAccepted", facet.buildFeatures.kspRuntimeMismatchAccepted.sorted())
        // packaging: only when the user configured something (defaults are applied at build time, not stored).
        if (!facet.packaging.isDefault) put("packaging", encodePackaging(facet.packaging))
    }

    override fun decode(values: Map<String, Any?>): AndroidFacet {
        val minSdk = values.int("minSdk") ?: 21
        return AndroidFacet(
            namespace = values["namespace"] as? String ?: "",
            compileSdk = values.int("compileSdk") ?: values.int("targetSdk") ?: 34,
            minSdk = minSdk,
            targetSdk = values.int("targetSdk") ?: minSdk,
            manifest = values["manifest"] as? String ?: "src/main/AndroidManifest.xml",
            versionCode = values.int("versionCode") ?: AndroidFacet.DEFAULT_VERSION_CODE,
            versionName = values["versionName"] as? String ?: AndroidFacet.DEFAULT_VERSION_NAME,
            manifestPlaceholders = decodePlaceholders(values),
            buildConfigFields = decodeBuildConfigFields(values),
            isApplication = values["isApplication"] as? Boolean ?: true,
            flavorDimensions = values.stringList("flavorDimensions"),
            buildTypes = values.tableList("buildTypes").map { decodeBuildType(it) }
                .ifEmpty { AndroidFacet.DEFAULT_BUILD_TYPES },
            productFlavors = values.tableList("productFlavors").map { decodeFlavor(it) },
            r8FullMode = values["r8FullMode"] as? Boolean ?: true,
            coreLibraryDesugaringEnabled = values["coreLibraryDesugaringEnabled"] as? Boolean ?: false,
            nonTransitiveRClass = values["nonTransitiveRClass"] as? Boolean ?: false,
            buildFeatures = BuildFeatures(
                viewBinding = values["viewBinding"] as? Boolean ?: false,
                compose = values["compose"] as? Boolean ?: false,
                parcelize = values["parcelize"] as? Boolean ?: false,
                serialization = values["serialization"] as? Boolean ?: false,
                kspProcessors = values.stringList("kspProcessors").toSet(),
                kspRuntimeMismatchAccepted = values.stringList("kspRuntimeMismatchAccepted").toSet(),
                buildConfig = values["buildConfig"] as? Boolean ?: true,
            ),
            packaging = decodePackaging(values.table("packaging")),
            applicationId = (values["applicationId"] as? String)?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * `packaging` as a nested inline table `{ resources = { excludes = [...], ... }, jniLibs = { ... },
     * noCompress = [...] }`; each sub-table and each list is emitted only when non-empty so the encoded map matches a reload.
     */
    private fun encodePackaging(p: AndroidPackaging): Map<String, Any?> = buildMap {
        if (!p.resources.isEmpty) put("resources", buildMap {
            if (p.resources.excludes.isNotEmpty()) put("excludes", p.resources.excludes.toList())
            if (p.resources.pickFirsts.isNotEmpty()) put("pickFirsts", p.resources.pickFirsts.toList())
            if (p.resources.merges.isNotEmpty()) put("merges", p.resources.merges.toList())
        })
        if (!p.jniLibs.isEmpty) put("jniLibs", buildMap {
            if (p.jniLibs.excludes.isNotEmpty()) put("excludes", p.jniLibs.excludes.toList())
            if (p.jniLibs.pickFirsts.isNotEmpty()) put("pickFirsts", p.jniLibs.pickFirsts.toList())
        })
        if (p.noCompress.isNotEmpty()) put("noCompress", p.noCompress.toList())
    }

    private fun decodePackaging(t: Map<String, Any?>): AndroidPackaging {
        val res = t.table("resources")
        val jni = t.table("jniLibs")
        return AndroidPackaging(
            resources = ResourcePackaging(
                excludes = res.stringSet("excludes"),
                pickFirsts = res.stringSet("pickFirsts"),
                merges = res.stringSet("merges"),
            ),
            jniLibs = JniLibsPackaging(
                excludes = jni.stringSet("excludes"),
                pickFirsts = jni.stringSet("pickFirsts"),
            ),
            noCompress = t.stringSet("noCompress"),
        )
    }

    private fun encodeBuildType(bt: BuildType): Map<String, Any?> = buildMap {
        put("name", bt.name)
        put("debuggable", bt.debuggable)
        put("minifyEnabled", bt.minifyEnabled)
        // Always emit (like minifyEnabled): the Module Settings UI derives its editable fields from the
        // encoded map, so a key omitted when false has no toggle — leaving no way to turn shrinkResources ON.
        put("shrinkResources", bt.shrinkResources)
        if (bt.proguardFiles.isNotEmpty()) put("proguardFiles", bt.proguardFiles)
        if (bt.consumerProguardFiles.isNotEmpty()) put("consumerProguardFiles", bt.consumerProguardFiles)
        if (bt.proguardRules.isNotEmpty()) put("proguardRules", bt.proguardRules)
        bt.applicationIdSuffix?.let { put("applicationIdSuffix", it) }
        bt.versionNameSuffix?.let { put("versionNameSuffix", it) }
        if (bt.manifestPlaceholders.isNotEmpty()) put(PLACEHOLDERS_KEY, encodePlaceholders(bt.manifestPlaceholders))
        if (bt.buildConfigFields.isNotEmpty()) put(BUILD_CONFIG_FIELDS_KEY, bt.buildConfigFields.map { it.encode() })
        bt.signingConfig?.let { put("signingConfig", it) }
    }

    private fun decodeBuildType(t: Map<String, Any?>): BuildType {
        val name = t["name"] as? String ?: "debug"
        return BuildType(
            name = name,
            debuggable = t["debuggable"] as? Boolean ?: (name == "debug"),
            minifyEnabled = t["minifyEnabled"] as? Boolean ?: false,
            shrinkResources = t["shrinkResources"] as? Boolean ?: false,
            proguardFiles = t.stringList("proguardFiles"),
            consumerProguardFiles = t.stringList("consumerProguardFiles"),
            proguardRules = t.stringList("proguardRules"),
            applicationIdSuffix = t["applicationIdSuffix"] as? String,
            versionNameSuffix = t["versionNameSuffix"] as? String,
            manifestPlaceholders = decodePlaceholders(t),
            buildConfigFields = decodeBuildConfigFields(t),
            signingConfig = t["signingConfig"] as? String,
        )
    }

    private fun encodeFlavor(pf: ProductFlavor): Map<String, Any?> = buildMap {
        put("name", pf.name)
        pf.dimension?.let { put("dimension", it) }
        pf.applicationId?.let { put("applicationId", it) }
        pf.applicationIdSuffix?.let { put("applicationIdSuffix", it) }
        pf.versionName?.let { put("versionName", it) }
        if (pf.manifestPlaceholders.isNotEmpty()) put(PLACEHOLDERS_KEY, encodePlaceholders(pf.manifestPlaceholders))
        if (pf.buildConfigFields.isNotEmpty()) put(BUILD_CONFIG_FIELDS_KEY, pf.buildConfigFields.map { it.encode() })
    }

    private fun decodeFlavor(t: Map<String, Any?>): ProductFlavor = ProductFlavor(
        name = t["name"] as? String ?: "",
        dimension = t["dimension"] as? String,
        applicationId = t["applicationId"] as? String,
        applicationIdSuffix = t["applicationIdSuffix"] as? String,
        versionName = t["versionName"] as? String,
        manifestPlaceholders = decodePlaceholders(t),
        buildConfigFields = decodeBuildConfigFields(t),
    )

    /**
     * Manifest placeholders as an array of `key=value` strings rather than a TOML inline table.
     *
     * Two reasons, both about the surrounding machinery rather than TOML: the Module Settings tab derives its
     * editable fields from this encoded map and renders a list of strings as an editable list but a nested map
     * as a raw, unparseable text box (so a table would be corrupted the moment the tab was saved); and a
     * string list is what the rest of this codec already round-trips. A value may itself contain `=`, so only
     * the FIRST one separates.
     */
    private fun encodePlaceholders(values: Map<String, String>): List<String> = values.map { "${it.key}=${it.value}" }

    private fun decodePlaceholders(t: Map<String, Any?>): Map<String, String> =
        t.stringList(PLACEHOLDERS_KEY).mapNotNull { entry ->
            val i = entry.indexOf('=')
            if (i <= 0) null else entry.substring(0, i).trim() to entry.substring(i + 1)
        }.toMap(LinkedHashMap())

    private const val PLACEHOLDERS_KEY = "manifestPlaceholders"

    /** `buildConfigFields`: a list of `<type> <NAME> = <value>` strings (see [BuildConfigField.encode]), for the
     *  same editable-list reason as the placeholders. An entry that does not parse is dropped. */
    private const val BUILD_CONFIG_FIELDS_KEY = "buildConfigFields"

    private fun decodeBuildConfigFields(t: Map<String, Any?>): List<BuildConfigField> =
        t.stringList(BUILD_CONFIG_FIELDS_KEY).mapNotNull(BuildConfigField::decode)

    private fun Map<String, Any?>.int(key: String): Int? = (this[key] as? Number)?.toInt()
    private fun Map<String, Any?>.stringList(key: String): List<String> =
        (this[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
    // LinkedHashSet keeps insertion order so the encoded list round-trips byte-identically.
    private fun Map<String, Any?>.stringSet(key: String): Set<String> = stringList(key).toCollection(LinkedHashSet())

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.table(key: String): Map<String, Any?> =
        (this[key] as? Map<*, *>)?.let { it as Map<String, Any?> } ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.tableList(key: String): List<Map<String, Any?>> =
        (this[key] as? List<*>)?.filterIsInstance<Map<*, *>>()?.map { it as Map<String, Any?> } ?: emptyList()
}
