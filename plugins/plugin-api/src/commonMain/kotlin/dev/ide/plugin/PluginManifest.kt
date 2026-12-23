// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.plugin

import dev.ide.platform.PluginId

/**
 * The plugin SPI version this build of the IDE loads. A plugin built outside the IDE declares the version it
 * was compiled against as [PluginManifest.apiVersion]; a mismatch is rejected at load rather than allowed to
 * fail later as a linkage error. Bumped whenever the SPI changes incompatibly.
 *
 * **Incompatibly includes adding a parameter to [PluginManifest].** Kotlin compiles a call that relies on
 * default arguments into a synthetic constructor whose descriptor names every parameter, so a plugin
 * compiled against a manifest with one field fewer calls a method the new one does not have. That is
 * source-compatible and binary-incompatible, and the difference is invisible until a plugin built against
 * the older artifact is loaded. `2` is where this moved when `1.2.0` added [PluginManifest.uiEntryPoints]:
 * every plugin built against `1.1.0` or earlier fails, and it is better that they are told so at the gate
 * than that they throw a `NoSuchMethodError` out of a constructor.
 *
 * `3` is where `2.0.0` moved it, for the same reason at a larger scale: the project model's closed
 * vocabularies ([dev.ide.model.ContentRole], [dev.ide.model.PlatformKind], [dev.ide.model.LibraryKind],
 * [dev.ide.model.LanguageLevel], [dev.ide.model.DependencyScope] and [dev.ide.model.ClasspathEntryKind])
 * stopped being enums so that a plugin can name a value of its own. A plugin compiled against the enums
 * references `Enum` members and `values()`/`valueOf` descriptors that no longer exist, which is a linkage
 * error at first touch rather than at load.
 *
 * `4` is where the multiplatform split moved it. Taking the SPI's platform-free core into `:model-api` and
 * converting the index layer changed 42 members of the surface published at `2.10.0`, none of it visible in
 * the source: `Externalizer` reads and writes `DataReader`/`DataWriter` rather than `java.io.DataInput` and
 * `DataOutput`, [dev.ide.index.IndexInput.sourcePath] is a `String`, the bulk query helpers moved off
 * `IndexQueries` onto `:model-api`'s `IndexQueriesKt`, `ProjectModelKt.module`/`workspace`/`contentRootsFor`
 * moved to `JvmProjectModelKt`, `SYNTHETIC_CLASS_EP`'s facade class moved with its file, and
 * [dev.ide.platform.Topic]`(name, Class)` stopped being a constructor. `:spi-compat` is what found them, and
 * this bump is what turns each one from a `NoSuchMethodError` under the user's hands into a refusal at the
 * gate with a reason on the plugin's row.
 */
const val PLUGIN_API_VERSION: Int = 4

/**
 * The version the SPI artifacts are published under, so a project that compiles against them can be
 * scaffolded with a coordinate that resolves:
 *
 * ```
 * compileOnly(platform("io.github.tyron12233:plugin-bom:2.7.0"))
 * compileOnly("io.github.tyron12233:plugin-api")
 * compileOnly("io.github.tyron12233:platform-core")
 * ```
 *
 * Independent of the IDE's own version, because the SPI changes far less often than the app ships.
 * Whether a plugin is *compatible* is decided by [PLUGIN_API_VERSION] and the manifest's
 * [PluginManifest.minHostVersion], never by this coordinate. The publishing configuration reads this
 * constant, so what a scaffolded project asks for and what is actually published cannot drift.
 *
 * Semver over the SPI *source* surface: a minor bump adds to it and leaves every existing plugin compiling.
 * Whether an already-compiled plugin still loads is a separate question, answered by [PLUGIN_API_VERSION].
 * `1.1.0` added the editor action tier (the `EDITOR` place, [action.CaretContext] on [action.ActionContext],
 * and the editing, caret and file [action.ActionEffect]s). `1.2.0` added the UI facet: a new artifact,
 * `plugin-ui-api`, and [PluginManifest.uiEntryPoints] to name the classes in it, which moved
 * [PLUGIN_API_VERSION] to `2`. `1.3.0` stopped requiring a plugin to declare a [PluginManifest] at all (see
 * [Plugin.manifest]), which is what keeps the next field from costing a version again.
 *
 * `2.0.0` is a major bump because it is the first change that can stop an existing plugin from *compiling*.
 * It opened the project model's closed vocabularies (see [PLUGIN_API_VERSION]) so that a plugin for a
 * language laid out unlike a JVM module can name its own content roles, platform, packaging, language level,
 * dependency scopes and classpath-entry kinds; the constants and `values()`/`valueOf` survive, but an
 * exhaustive `when` over one of them now needs an `else`. It also:
 *
 *  - promoted the model registries a plugin needs to reach ([dev.ide.model.FacetCodecRegistry],
 *    [dev.ide.model.ModuleTypeRegistry], [dev.ide.model.ProjectTemplateRegistry],
 *    [dev.ide.model.FileIconRegistry]) out of the unpublished `project-model-impl` into `project-model-api`;
 *  - added `dev.ide.lang.CompilationContextProvider`, so a plugin supplies the analysis inputs for its own
 *    language rather than receiving the model's JVM reading of a module, and gave
 *    `dev.ide.lang.CompilationContext` defaults for every member a non-JVM language has no answer for
 *    (`outputDir` became nullable, which narrows an existing override rather than breaking it);
 *  - added the `lang.backend`, `model.moduleType` and `model.facet` capabilities such a plugin declares.
 *
 * `docs/plugin-spi-2.0-migration.md` is the upgrade path for a plugin written against `1.x`. Note that
 * `2.0.0` itself was never published, so `2.1.0` below is the first `2.x` coordinate that resolves; it
 * carries the whole of the change described above.
 *
 * `2.1.0` opened the interpreter: a new artifact, `interp-api`, through which a plugin runs the code in the
 * user's project, plus the pieces a plugin needs to show or run the result. It is additive over `2.0.0`, so
 * [PLUGIN_API_VERSION] stays at `3`. It added:
 *
 *  - `dev.ide.interp.api.CodeInterpreter` (the `platform.codeInterpreter` service) and its sessions, for
 *    interpreting a project's Kotlin source with no compile step or its compiled classes on the bytecode VM;
 *  - `dev.ide.plugin.ui.EditorPreview`, a preview pane for a file kind the IDE's own four do not cover, and
 *    `UiRegistration.editorPreview` to register one;
 *  - the interpret-run surface in `build-api` (`ProgramInterpreter`, `InterpretRunRequest`,
 *    `InterpretExecTask`, `ProgramIo` and `RunWindow`, previously unpublished), and
 *    `BuildContext.programInterpreter`, so a plugin's own Run row can run what it built;
 *  - the `interp.run` and `ui.editorPreview` capabilities.
 *
 * `docs/plugin-interpreter.md` is the guide to that surface.
 *
 * `2.2.0` opened the user's resources: [dev.ide.model.ModuleResources] (the `platform.moduleResources`
 * service), through which a plugin reads what a module holds and generates into it. Additive over `2.1.0` in
 * an already-published artifact (`project-model-api`), so [PLUGIN_API_VERSION] stays at `3` and no coordinate
 * is added to `plugin-bom`. It added:
 *
 *  - the module-type-neutral half: `resourceRoots` and `putResourceFile` over any [dev.ide.model.ContentRole],
 *    plus [dev.ide.model.contentRootsFor] under them. This is what "generate a file into the user's module
 *    and have the IDE notice" needed: writing the file was always possible, and getting the build, the index
 *    and the editor to see it was not. It works on `src/main/resources`, on `assets/`, and on a role a plugin
 *    defined for a module type of its own;
 *  - the Android resource model on top: the query half ([dev.ide.model.ResourceEntry],
 *    [dev.ide.model.ResourceFilter]), reading the same merged, buffer-aware repository the IDE's own
 *    `@type/name` resolution and synthetic `R` read, and `putValueResource`/`createResourceFile`, which are
 *    the engine's resource authoring with the module, the conflict policy and the outcome named
 *    ([dev.ide.model.ResourceConflict], [dev.ide.model.ResourceWrite]) where the quick fix they were written
 *    for had all three implied. A module whose type is not Android's is answered, not thrown at.
 *
 * A plugin that writes declares [PluginCapabilities.FS_WRITE]; nothing here needed a capability of its own.
 *
 * `2.2.0` also opened three SPI modules that were finished and simply never published, none of which needed
 * an API change to do it: `vcs-api` (version-control providers, which the built-in Git plugin already
 * dogfoods), `agent-api` (agent tools, the workspace they act on, and the provider-neutral LLM interface),
 * and `block-api` (block-editor mappings). `plugin-bom` therefore pins coroutines as well as Compose, since
 * `agent-api` exposes `Flow` and a plugin's suspend code has to bind to the copy the IDE bundles.
 *
 * And it added [PluginRegistration.dataDir], a directory a plugin owns for state that is not a setting:
 * [dev.ide.platform.settings.PreferenceStore] covers string key/value, and a plugin with a cache or a
 * downloaded index was otherwise picking a path the IDE neither cleans up nor backs up.
 *
 * `2.3.0` opened facet configuration to a plugin that does not own the facet:
 * [dev.ide.model.ModifiableModule.putFacetData] writes one as its `module.toml` table plus values, with no
 * [dev.ide.model.Facet] instance to encode. A project template scaffolding a module of another plugin's type,
 * or an importer translating a foreign build file, knows the table and the values but not the class, which
 * only the plugin declaring the facet has. The way through before was to declare a duplicate facet and aim
 * its codec at the same table, which silently takes over that table's persistence for every module in every
 * project. Additive over `2.2.0`, so [PLUGIN_API_VERSION] stays at `3`. It also tightened what the model
 * accepts around facets, all of it previously undetected until a save or a later read:
 *
 *  - a facet table in [dev.ide.model.RESERVED_FACET_TABLES] is refused, by both `putFacetData` and
 *    [dev.ide.model.FacetCodecRegistry.register]. Those tables are the model's own, and a facet claiming one
 *    overwrote the module's configuration on the next save;
 *  - facet values are checked against what TOML can hold where they are staged, so a codec emitting a null or
 *    a value type with no representation names its own table instead of failing an unrelated save later;
 *  - a `module.toml` table two codecs claim is logged, naming both. Last registration still wins, but the
 *    loser keeps working through [dev.ide.model.FacetCodecRegistry.codecFor], so the takeover had no symptom.
 *
 * `2.4.0` opened the editor's appearance: [dev.ide.plugin.editor.EditorDecorationProvider] on
 * `platform.editorDecoration` marks up the text of any open file with tinted ranges, gutter glyphs and
 * inlays. Semantic highlighting, folding and type hints were already contributable, but only by implementing
 * a whole `dev.ide.lang.LanguageBackend` for a language, which a coverage tint, a version-control change bar
 * or a bookmark has no business doing: they apply to files in every language and know nothing about parsing
 * one. Additive, so [PLUGIN_API_VERSION] stays at `3`.
 *
 * A decoration is data, and its color is a role ([dev.ide.plugin.editor.DecorationTint]) the host resolves
 * against the active theme rather than a literal: the IDE's themes are generated, so a plugin has nothing
 * fixed to have hard-coded. Providers are pulled on the editor's own debounced pass run, so a provider needs
 * no channel into the UI and is cancelled when the user types. It also added
 * [PluginCapabilities.UI_EDITOR_DECORATION], which is worth declaring because it is the one contribution
 * that changes how the user's own code looks rather than adding a surface they choose to open.
 *
 * `2.5.0` finished the editor surface with the two things a decoration cannot be, both in `plugin-ui-api` and
 * both registered by a UI facet ([PluginCapabilities.UI_EDITOR_LAYER],
 * [PluginCapabilities.UI_EDITOR_PAINTER]). Additive, so [PLUGIN_API_VERSION] stays at `3`.
 *
 *  - `dev.ide.plugin.ui.EditorLayer` places real composables at document positions, anchored at an offset,
 *    after a line, or on a row above one. A hover card, an inline button and a code-lens row need touch
 *    targets and Material components, which no amount of data can express. The host positions them in the
 *    layout phase, so they scroll with the text without recomposing.
 *  - `dev.ide.plugin.ui.EditorPainter` draws into the editor's canvas, below the text or above it. This is
 *    the escape hatch for the one thing the decoration tier refuses on purpose: a plugin whose colors are its
 *    own (a blame heatmap, a coverage gradient) rather than one of the theme's named roles.
 *
 * The painter is also the first contribution in the SPI that runs inside a draw, which is why it is the only
 * one with a failure policy of its own: a painter that throws is retired for the rest of the session rather
 * than retried, because a draw that throws once throws every frame. `plugin-ui-api` gained a `compileOnly`
 * dependency on compose-ui for that one signature, on the same terms as the runtime it already had.
 *
 * `2.6.0` opened the tab itself: `dev.ide.plugin.ui.EditorViewMode` adds a surface beside the IDE's own Code,
 * Blocks, Preview and Split, and its `isDefault` claim decides which files OPEN into that surface, which is
 * how a plugin comes to own a file kind. Additive, so [PLUGIN_API_VERSION] stays at `3`.
 *
 * A pane is a view of the tab's buffer rather than a second copy of it: `replaceText` writes through the one
 * document the code editor edits, so a pane's edit is undoable, is analysed, and marks the tab dirty exactly
 * as typing does, and the user can switch to Code and see what the pane wrote. Code stays reachable from the
 * toggle even for a claimed kind, deliberately: a pane can be wrong about a file, and a user who cannot see
 * the text has no way to find out why.
 *
 * The registry behind this existed and was never wired to anything. Wiring it also meant opening the UI's own
 * `EditorViewMode` from an enum into a value over its persisted id, the same move the project model's
 * vocabularies made in `2.0.0` and for the same reason. The four built-in ids are unchanged, so no session
 * file moved.
 *
 * `2.7.0` added a keymap: `dev.ide.plugin.keymap` and `platform.keyBinding`, so a plugin can bind a keyboard
 * shortcut and a user can rebind one. Additive, so [PLUGIN_API_VERSION] stays at `3`.
 *
 * A binding is a `Shortcut` (one press or a chord) plus an action id plus a `KeyContext`, and a shortcut's
 * `Primary` modifier is Command on macOS and Control elsewhere, which is exactly what the IDE's shortcuts
 * meant when they were `isCtrlPressed || isMetaPressed` conditions. Three layers resolve a press, in
 * decreasing authority: the user's own bindings, then the contributions on the extension point, then nothing.
 * The user always wins, or rebinding would be advisory. A shortcut two commands claim is reported rather than
 * resolved silently, since the loser looks broken to whoever presses the key.
 *
 * The editor's own shortcuts moved onto it: roughly twenty `if` conditions inside the editor's key handler
 * became `dev.ide.ui.ext.EDITOR_KEY_DEFAULTS`, a table the editor falls back to when no engine is present and
 * the engine turns into bindings when it is. Each modifier variant that used to be a branch inside one
 * handler (declaration vs implementation, next vs previous diagnostic, line vs block comment) is now its own
 * command, and so independently rebindable.
 *
 * What deliberately did NOT move: caret motion, text input, and the keys a popup or a live template owns
 * while it is open. Those are the text-input and modal contracts rather than commands, they have no action to
 * bind to, and an IME commit is not a key press at all.
 *
 * `2.8.0` opened the IDE's lifecycle events. Editor sessions, builds, runs, analysis results, the open
 * project and indexing were already published on the application message bus, but the topics naming them sat
 * in the unpublished `ide-core`, so only a plugin compiled into the IDE could subscribe: an installed plugin
 * had [PluginRegistration.busConnection] and nothing it was able to name to pass it. Each topic moved to the
 * api module that already owns its payload, so this is additive in artifacts that were already published.
 * [PLUGIN_API_VERSION] stays at `3` and no coordinate is added to `plugin-bom`.
 *
 *  - `dev.ide.build.BuildTopics`, `BUILD` and `RUN`, carrying the module, a build's task ids and its coarse
 *    failure bucket, and a run's exit code;
 *  - `dev.ide.analysis.AnalysisTopics.ANALYSIS`, carrying a file's merged [dev.ide.analysis.Diagnostic]s,
 *    which is the same stream the editor underlines and the Problems view shows;
 *  - `dev.ide.index.IndexTopics.INDEXING`, carrying the terminal [dev.ide.index.IndexStatus]. This is the
 *    coarse form of the readiness gate index-backed features already honour, for a plugin that queries the
 *    index off a trigger of its own and would otherwise read "not built yet" as "no such symbol";
 *  - `dev.ide.model.event.ProjectTopics.LIFECYCLE`, the open project itself changing, beside the
 *    model-commit topic that was already in that module. A plugin's `register` runs before any project is
 *    open, so this is also how one learns it has a project at all;
 *  - `dev.ide.plugin.editor.EditorTopics.EDITOR`, which files are open and where the caret is, beside the
 *    decoration provider `2.4.0` added. A provider is pulled per file on the highlighting pass and is the
 *    right layer for anything drawn on the text; these are for a plugin keeping its own view of the session.
 *
 * The bus keys a subscription by [dev.ide.platform.Topic.name] rather than by the constant, so those six
 * names are themselves the published contract: renaming one unsubscribes every plugin built against an
 * earlier artifact, and nothing fails to compile on either side.
 *
 * `2.9.0` let a contributed screen take part in Back. Every contributed screen renders on one host route, so
 * `ScreenContext.openScreen` swapped the id underneath and a single press left the whole run: a panel that
 * opened a detail view of its own, and the detail view a third screen, could not be returned to either one.
 * The host now carries a real stack, and a contributed screen's id rides it with the rest, so `openScreen`
 * pushes and Back restores the screen that was showing. Only the bottom of a run steps out to whatever opened
 * the first screen, which is what the single return target used to mean for all of them. Additive in
 * behaviour a plugin can observe rather than in signature, so nothing fails to compile against `2.8.0`.
 *
 * Beside it, `dev.ide.ui.ext.ScreenBackHandler` is the claim a screen holds on the gesture while it has
 * somewhere of its own to go. There was no way to say that at all: a wizard on step three, an open detail
 * pane or an unsaved form was torn down whole on the first press, and a plugin's only recourse was to draw a
 * Back button and hope the user used it. `enabled` is read on every press so one handler follows a screen's
 * state, nested claims resolve innermost-first, and the claim lives exactly as long as the composable that
 * holds it. `ScreenBackRegistry` is the same seam for a controller or a test outside a composition.
 * [PLUGIN_API_VERSION] stays at `3`.
 *
 * `2.10.0` is what a plugin for a compiled, non-JVM language needs, found by building one (C and C++ through
 * the NDK) against `2.9.0` and hitting each gap in turn. Four additions, all to artifacts that were already
 * published; [PLUGIN_API_VERSION] stays at `3` and `plugin-bom` gains no coordinate.
 *
 *  - `dev.ide.plugin.ui.EditorLanguage` and `UiRegistration.editorLanguage`. The editor's *text* layer was
 *    the one part of the platform a language could not reach: a plugin could contribute a
 *    [PluginCapabilities.LANG_BACKEND] with parsing, resolution, completion and semantic highlighting, and
 *    its files still opened as grey text with no Toggle Comment, no bracket auto-close and no smart indent.
 *    Semantic highlighting does not cover it, because it is asynchronous and debounced: without a profile
 *    there is no coloring at all while the user types. `EditorLanguage` also carries `directivePrefix`, so a
 *    preprocessor line reads as one (`#include <stdio.h>`) rather than as a run of operators. Declared as
 *    [PluginCapabilities.UI_EDITOR_LANGUAGE], because a profile may claim a suffix the IDE already colors
 *    and take that language's appearance over.
 *  - [PluginRegistration.nativeLibraryDir] and [PluginRegistration.nativeLibrary]. A plugin that packages an
 *    executable or a JNI library had no supported way to name its path. This is not a convenience: since
 *    Android 10 an app may not `exec()` or `dlopen()` a file it wrote into its own storage, so the
 *    install-time-unpacked library directory is the ONLY place a plugin can run a binary from, and a
 *    toolchain downloaded into [PluginRegistration.dataDir] can be read but never executed.
 *  - `dev.ide.platform.notify.UserMessages` and `USER_MESSAGES`. An engine facet has no screen of its own, so
 *    a plugin could report only through the build console (if it happened to be inside a build) or the log
 *    (which nobody has open). `show` and `startProgress` cover telling and waiting; asking is deliberately
 *    absent, since a plugin that needs an answer contributes a `dev.ide.plugin.ui.Overlay` and renders its
 *    own prompt, with its own wording and validation rather than one the host imposes.
 *  - `dev.ide.model.sync.ImportContributor` and `IMPORT_CONTRIBUTOR_EP`. `ProjectImporter` is
 *    all-or-nothing, which is right for a build system and wrong for a plugin that understands one *feature*
 *    of a build system somebody else reads. A plugin adding C and C++ knows what `externalNativeBuild { }`
 *    means and nothing else about Gradle; its only options were to replace the Gradle importer, or to re-read
 *    the build files behind its back and keep a model the next Sync silently invalidates. A contributor runs
 *    on the first import and on every Sync, so the two cannot disagree.
 *
 * `3.0.0` is a major bump for the reason `2.0.0` was one: it changes what an already-compiled plugin links
 * against. Nothing was designed away. Taking the SPI's platform-free core into `model-api` and converting
 * the index layer to common code rewrote 42 members of the surface published at `2.10.0` without touching a
 * line of anyone's source: `Externalizer` reads and writes `DataReader`/`DataWriter` instead of
 * `java.io.DataInput`/`DataOutput` (the BYTES are unchanged, the signatures are not), `IndexInput.sourcePath`
 * is a `String`, the bulk query helpers extend `IndexQueries` from `model-api`'s `IndexQueriesKt` rather than
 * `IndexService`, `ProjectModelKt.module`/`workspace`/`contentRootsFor` moved to `JvmProjectModelKt` with
 * their file, `SYNTHETIC_CLASS_EP`'s facade moved the same way, and [dev.ide.platform.Topic]`(name, Class)`
 * became a factory function rather than a constructor.
 *
 * None of that is visible to a compiler and all of it is fatal to a plugin compiled against `2.10.0`, which
 * is why [PLUGIN_API_VERSION] moves to `4` in the same release: such a plugin is refused at the gate, with
 * the mismatch on its row, instead of loading and throwing `NoSuchMethodError` under the user's hands. The
 * fix for a plugin author is a recompile; `docs/plugin-spi-3.0-migration.md` is the upgrade path, and
 * `:spi-compat` is what found the 42 and now holds this surface for the next time.
 *
 * `3.0.0` also publishes `model-api` for the first time (the platform-free core: the symbol model, the DOM,
 * `VirtualFile`, `ContentHash`, the portable filesystem and `Coordinate`), which is where a plugin's imports
 * of those types now resolve from. `platform-core` keeps exposing them as an `api` dependency, so an import
 * that already compiled still does.
 *
 * And it opens the editor's colors, which became a user-editable scheme rather than a fixed palette in the
 * same release. `dev.ide.plugin.ui.ColorAttribute` plus `UiRegistration.colorAttribute` add entries to that
 * scheme, so a contributed language's own constructs get a color the user can set instead of borrowing a
 * built-in's. `dev.ide.plugin.ui.EditorLanguage.tokenColorKeys` is the other half: it points a language's
 * token types at those attributes, the way the host already reads a token type differently per
 * [dev.ide.plugin.ui.SyntaxStyle] family. Declared as [PluginCapabilities.UI_COLOR_ATTRIBUTE], because
 * registering under a key the IDE already uses replaces that entry's defaults and so changes how a built-in
 * language looks. `docs/editor-color-schemes.md` is the guide.
 *
 * `tokenColorKeys` is a new constructor parameter on a class published at `2.10.0`, so `EditorLanguage`'s
 * constructor descriptor changed with it — one more member on the list this bump already covers, and the
 * reason it is safe to add here rather than in a later minor. `:spi-compat` named it; the baselines pin the
 * shape being published.
 *
 * `3.1.0` closes two gaps the NDK plugin was working around. Both are additions; [PLUGIN_API_VERSION] stays
 * at `4`, and a plugin that calls them still loads on a `3.0.0` host, where the call throws a
 * `NoSuchMethodError` it can catch and fall back from.
 *
 *  - `dev.ide.build.BuildConfiguration.addNativeLibraries` and `nativeLibraries`. A plugin that compiles
 *    native code had nowhere to put the result that a build would package. The Android merge reads only a
 *    module's declared `jniLibs` roots, so the library went into `src/main/jniLibs`, among the user's own
 *    files and into their version control. The plugin now declares a directory under the module's build
 *    directory together with the task that writes it, and the Android build merges it into the APK, or into
 *    an AAR's `jni/` for a library target, ordered after that task.
 *  - `dev.ide.lang.completion.CompletionParams.module`. Diagnostics were handed the file's `Module` through
 *    `AnalysisTarget` and completion was not, so a contributor could not read the module's configuration and
 *    ran with defaults or with whatever diagnostics last recorded. `language-api`'s common code now depends on
 *    `project-model-api` for it, which was already a dependency of its JVM half.
 *
 * And four more, found by building JNI support into the same plugin:
 *
 *  - `dev.ide.analysis.WorkspaceEdit.createFile` (and `plus`). A quick fix could edit only files that exist;
 *    the C++ function a `native` method is missing, in a module with no C++ yet, has to go into a new one.
 *  - `dev.ide.analysis.DeclarationProvider` and `DECLARATION_PROVIDER_EP`. Go to Declaration was the Kotlin
 *    service and Android resources, with no seam, so a declaration across a language boundary (a Java
 *    `native` method's C++ body) could only be a gutter mark. Asked once the built-ins found nothing, and
 *    listed beside them in the Go-to menu.
 *  - `dev.ide.plugin.ui.NewFileTemplate`, `UiRegistration.newFileTemplate` and
 *    [PluginCapabilities.UI_NEW_FILE_TEMPLATE]. The New menu was a closed list; a plugin can now add a kind
 *    of file to it, with the host's name dialog and the plugin's own content.
 *  - `dev.ide.plugin.action.ActionContext.workspaceServices` and `dev.ide.model.ModuleSources.setFacetData`.
 *    An action was handed paths and no model, so "add this feature to the module" had no module to add it
 *    to; and nothing a plugin could reach would set a facet and save it.
 *
 * `3.2.0` lets a plugin's own Run row run an interactive program in the Run console:
 * `dev.ide.build.RunAction.console` and `dev.ide.build.RunConsole`. A contributed row could only stream into
 * the build log, or run JVM bytecode through `BuildContext.programInterpreter`; a native program (the NDK
 * plugin's C and C++ console apps) had no way to reach the terminal, its input bar or its Stop. The host now
 * opens the console session for a row that asks and hands its `ProgramIo` to the graph. Additive, and a
 * property rather than a constructor parameter, so `RunAction`'s published constructor is unchanged;
 * [PLUGIN_API_VERSION] stays at `4`, and on a `3.1.0` host the setter throws a `NoSuchMethodError` a plugin
 * can catch.
 *
 * `3.3.0` lets a plugin teach the IDE a language through a Language Server Protocol server, and opens the
 * editor features that were Java- and Kotlin-only to every plugin language:
 * - `lsp-api` (new coordinate): `dev.ide.lsp.LanguageServerDefinition` on `LANGUAGE_SERVER_EP`
 *   (`platform.languageServer`), `LanguageServerConnection` (with a `process` factory) and
 *   `LanguageServerContext`. The host's client turns a definition into diagnostics, completion, code actions,
 *   navigation, usages, rename, semantic colours, folding, formatting, signature help, inlay hints, hover and
 *   the structure view. Capability [PluginCapabilities.LANG_SERVER].
 * - `analysis-api`: `NavigationProvider` on `NAVIGATION_PROVIDER_EP` (Go to Implementation / Type
 *   Declaration), `ReferenceProvider` on `REFERENCE_PROVIDER_EP` (Find Usages, Highlight Usages) and
 *   `RenameProvider` on `RENAME_PROVIDER_EP`, with `NavigationKind`, `SymbolReference`, `RenameTarget` and
 *   `RenameResult`. Find Usages and Rename were hardwired to the Java and Kotlin backends.
 * - `model-api`: `DocFormat.MARKDOWN`, for a hover's Markdown.
 * - `build-api`: `TestProvider` on `TEST_PROVIDER_EP` (`platform.testProvider`), `TestDeclaration` and
 *   `TestReport`: a plugin language's tests get gutter run marks, a Run-picker row and the Tests tab (with
 *   re-run), which were the JVM's alone. `build-api` now depends on `language-api` for `LanguageId`.
 * The editor's folding pass now runs for every file, as the semantic pass already did. Additive, so
 * [PLUGIN_API_VERSION] stays at `4`.
 *
 * `3.4.0` adds [PluginRegistration.privateDataDir], a per-plugin directory on the IDE's private storage, for
 * what [PluginRegistration.dataDir] (shared storage) cannot hold: symbolic links, and files no other app may
 * read. A plugin that needed that had picked a path of its own under the app's data, which nothing tracked, so
 * it outlived the plugin. The IDE now lists both directories of an uninstalled plugin and deletes them when
 * the user asks. Additive, so [PLUGIN_API_VERSION] stays at `4`; on an older host reading the property throws
 * `NoSuchMethodError`, which a plugin can catch.
 *
 * `3.4.0` also adds `dev.ide.model.AndroidModules` on `ANDROID_MODULES` (`platform.androidModules`,
 * WORKSPACE) in `project-model-api`: each Android module's configuration as the build resolves it (SDK levels,
 * namespace and application id, build features, build types, flavors, every variant with its application id,
 * and the variant the editor analyses). A plugin could not read any of it, since the facet lives in the
 * unpublished Android support module. Read-only, and its types are interfaces, so it can grow without a break.
 * On an older host the key resolves to nothing.
 *
 * And `dev.ide.plugin.ui.UiRegistration.colorScheme` with `dev.ide.plugin.ui.ColorScheme`
 * ([PluginCapabilities.UI_COLOR_SCHEME]): a plugin ships whole editor color schemes, as the JSON the IDE's
 * scheme editor exports, listed beside the presets and read-only like them. A plugin could add entries to a
 * scheme (`colorAttribute`) but not a scheme, so a theme plugin was not possible. With it,
 * `UiRegistration.appTheme` and `dev.ide.plugin.ui.AppTheme` ([PluginCapabilities.UI_APP_THEME]): the whole
 * app's Material palette, dark and light, as Material Theme Builder exports it, offered as an Accent choice.
 *
 * And `dev.ide.model.ModuleDependencies` on `MODULE_DEPENDENCIES` (`platform.moduleDependencies`, WORKSPACE)
 * in `project-model-api`: search the repositories, list an artifact's versions, read a module's resolved graph
 * with its version conflicts, and add a library, a BOM or a repository the way the Dependencies screen does
 * ([PluginCapabilities.MODEL_DEPENDENCIES]). A plugin could attach a declaration nothing had resolved, and
 * could not check that a coordinate existed first.
 *
 * And `dev.ide.lang.KotlinGeneratedMemberProvider` on `KOTLIN_GENERATED_MEMBER_EP`
 * (`platform.kotlinGeneratedMembers`) in `language-api`: the editor half of a Kotlin compiler plugin, the
 * members it generates, so they complete and resolve. The engine's own point spoke the Kotlin backend's
 * internal source model; this one speaks a read-only class view and plain member descriptions.
 *
 * `3.5.0` adds `dev.ide.analysis.Reanalysis` on `REANALYSIS` (`platform.reanalysis`, WORKSPACE) in
 * `analysis-api`: a plugin asks for the open files, or some of them, to be analyzed again. The editor re-ran
 * analysis only on an edit, an index or build settling, or a file changing on disk, so a plugin whose findings
 * hang off state of its own (its settings, a compile database, a daemon) left stale diagnostics on screen until
 * the user typed, and the only way round it was to fake a file change. It drops no cache, the IDE's or the
 * plugin's. Additive, so [PLUGIN_API_VERSION] stays at `4`; on an older host the key resolves to nothing.
 *
 * `3.6.0` adds `dev.ide.plugin.ui.NewFileKind` and a `kinds` constructor on `NewFileTemplate` in
 * `plugin-ui-api`: one New-menu row whose dialog offers a choice of what to start (Class, Interface, Enum),
 * as the IDE's own New Kotlin file does. A plugin could only register one row per sort of file. Additive; on
 * an older host the new constructor is missing and the call throws a `LinkageError`.
 *
 * `3.7.0` adds two things a plugin with a Run of its own had to reach past the SPI for.
 * `dev.ide.plugin.editor.GutterActions` in `plugin-api` names the action id that makes a gutter mark start a
 * Run task; the editor already honoured that id for its own run marks, and a plugin could only copy the text.
 * `dev.ide.build.RunSettings` on `RUN_SETTINGS` (`platform.runSettings`, WORKSPACE) in `build-api` gives the
 * entry point chosen on a module's Run card in Module Settings, which is shown for a plugin's module types
 * but was readable only from the project's settings file. Additive; on an older host the key resolves to
 * nothing, and the gutter id is a constant the plugin carries.
 *
 * `3.8.0` adds `dev.ide.build.BuildConfiguration.addAssets` and `assets`, the assets counterpart of
 * `addNativeLibraries`: a directory under the module's build directory, laid out as an `assets` folder, that
 * the Android build packages into the APK or bundle after the task that writes it. The Dart plugin builds a
 * Flutter app's APK through it (the compiled program and its `flutter_assets`). Additive; on an older host the
 * call throws a `NoSuchMethodError` the plugin can catch.
 *
 * It also adds `dev.ide.model.sync.ProjectImporter.syncBeforeBuild`: an importer whose model follows files a
 * tool rewrites (a pub package's Flutter plugins, which `pub get` decides) is synced before a build when its
 * watched files changed, in the IDE's process, with dependencies re-resolved, so the build sees the new modules.
 * An IDE-owned project's sync now removes only the modules and dependencies the previous sync produced, so what
 * the user added in the IDE survives it. Defaulted to false; an older host never asks.
 *
 * And `dev.ide.build.AndroidRunParticipant` on `ANDROID_RUN_PARTICIPANT_EP` (`platform.androidRunParticipant`): a
 * plugin joins the host's Run of an Android app module, with extras on its launch intent and a session in the Run
 * console once it launched. The Dart plugin makes a Flutter app's Run Debug `flutter run` with it: the app's own
 * APK, attached for hot reload. An older host never consults it.
 *
 * And `PluginManifest.optionalDependsOn` (TOML `optionalDependsOn = [...]`): plugins this one works with but
 * does not need. A present one loads first; a missing one blocks nothing, and the Plugins screen offers to get
 * it, as it now also does for a missing [PluginManifest.dependsOn]. An older host ignores the key.
 *
 * `3.9.0` opens the index to a plugin both ways. `dev.ide.index.INDEX_QUERIES` (`platform.indexQueries`,
 * WORKSPACE) in `index-api` answers queries against any index, the plugin's own included, from anywhere it
 * holds the workspace's services; before, only an analyzer, quick fix or intention could ask, through
 * `AnalysisTarget.index`. And `IndexExtension.sourceFileExtensions` in `model-api` names the file types an index
 * needs read: the source walk read only `.java` and `.kt`, so an index over `.swift` or `.dart` files was never
 * handed one. Those files are now walked under the source roots and re-indexed on save and create. Additive; an
 * older host never reads the suffixes, and naming the key there throws a `LinkageError` a plugin can catch.
 *
 * `3.10.0` lets a language-server plugin reach its running server: `LanguageServerContext.notifyConfigurationChanged()`
 * re-sends the definition's configuration as `workspace/didChangeConfiguration` (a package was installed and the
 * search paths grew), and `LanguageServerContext.restart()` shuts the server down so the next request starts it
 * afresh. Defaulted no-ops; an older host never calls them, and a plugin that does there throws a `LinkageError`.
 *
 * `3.11.0` adds [PluginRegistration.metrics], a plugin's numbers for the opt-in performance report, and
 * `dev.ide.build.ProgramIo.stderr` in `build-api`: a runner sends what its program writes to the error stream
 * there, and the Run console draws it in the error color. It defaults to `stdout`, so a host that keeps the two
 * together needs nothing; a runner that calls it on an older host throws a `LinkageError`.
 *
 * It also adds `dev.ide.model.DependencyScope.CORE_LIBRARY_DESUGARING` in `project-model-api`, AGP's
 * `coreLibraryDesugaring` configuration: on no classpath, it holds the desugaring runtime an Android app's build
 * compiles in with L8. A plugin that reads it on an older host throws a `LinkageError`.
 *
 * `3.12.0` lets a plugin handle the keys typed in the code editor before the editor does: `dev.ide.plugin.ui.
 * EditorKeyHandler`, registered with `UiRegistration.editorKeyHandler` (capability `ui.editorKeys`). The handler
 * reads the buffer and the selection, moves the caret, selects and edits through `EditorKeyContext`, and may set
 * the caret's shape: what a modal editing scheme such as Vim needs. A hardware keyboard only: a touch keyboard
 * sends text, not keys. It also makes a `KeyBinding` to a plugin's own action run that action; the editor used
 * to resolve the key and then let it through as text. On an older host `editorKeyHandler` throws a
 * `LinkageError` a plugin can catch.
 *
 * It also lets a plugin drive an open editor directly, at any time: `UiContext.activeEditor()` and
 * `UiContext.editorFor(path)` return a `dev.ide.plugin.ui.EditorHandle` (capability `ui.editorControl`) to read the
 * text and selection, edit, select, scroll, focus, run commands and listen for changes, from any thread. Both are
 * defaulted to null, so an older host answers that no editor is open.
 *
 * `3.13.0` opens the AI agent to plugins: `dev.ide.agent.AGENT_TOOL_EP` (tools the model can call, gated like the
 * built-in ones), `AGENT_CONTEXT_EP` (an `AgentContextProvider` adding to the prompt) and `LLM_PROVIDER_EP` (model
 * providers in the provider sheet), with capabilities `agent.tool`, `agent.context` and `agent.provider`.
 * `agent-api` now depends on `model-api`, for `ExtensionPoint`. An older host has no such extension points, so a
 * registration there throws a `LinkageError` a plugin can catch.
 *
 * `3.14.0` adds `EditorPaintLayer.Overlay` to `plugin-ui-api`: an editor painter drawn last, over the gutter and
 * the sticky headers, for something that must stay on top (a minimap). An older host has no such layer, so a
 * plugin that names it fails to link there: declare `minHostVersion = "3.56.0"`, or fall back to `AboveText`.
 *
 * `3.15.0` opens the debugger to plugins: `dev.ide.build.DEBUGGER_EP`, a `Debugger` that gives the debugged form of a
 * plugin's own Run rows and a `DebugSession` the IDE's Debug tab, breakpoints and paused line are driven by. An older
 * host has no such extension point, so a registration there throws a `LinkageError` a plugin can catch. It also adds
 * `ProjectTemplate.usesPackageName`, which an older host never asks for.
 */
const val PLUGIN_SPI_VERSION: String = "3.15.0"

/**
 * A plugin's identity and load-order metadata. Built-ins construct this as a Kotlin literal on their entry
 * point; the same shape round-trips through TOML for a future externally-packaged plugin, so the loader for
 * that tier parses into this exact type without an SPI change.
 *
 * The internal (one-classpath) tier uses [id]/[name]/[version]/[apiVersion]/[dependsOn]. The remaining fields
 * are carried but inert until the external/dex tier enforces them: [entryPoints] and [uiEntryPoints] (the
 * class FQCNs a loader instantiates, unused for built-ins, where the class *is* the entry point),
 * [capabilities] (declared, prompted, and enforced only for untrusted code), [minHostVersion], and [trusted]
 * (built-ins are trusted; an external plugin defaults untrusted).
 */
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    /** Host plugin-SPI/ABI compatibility floor. Bumped when this SPI changes incompatibly. */
    val apiVersion: Int = PLUGIN_API_VERSION,
    /** Ids of plugins that must load before this one. Drives the topological load order. */
    val dependsOn: List<String> = emptyList(),
    /** One-line human-readable summary, shown in the Plugins settings UI. */
    val description: String = "",
    /** An essential plugin cannot be disabled — the IDE cannot function without it (the platform substrate,
     *  the default language backend + resolution fallback, the engine's core scoped services). Essentials and
     *  everything they transitively depend on stay loaded regardless of the user's disabled set. */
    val essential: Boolean = false,

    // Inert until the external/dex tier (parsed + carried now, enforced by that tier's loader):
    val entryPoints: List<String> = emptyList(),
    /**
     * The class FQCNs implementing the UI facet (`dev.ide.plugin.ui.UiPlugin`, from the `plugin-ui-api`
     * artifact), instantiated off the same classloader as [entryPoints], so a plugin's two facets can call
     * each other directly.
     *
     * Independent of [entryPoints]: a plugin may declare either list, or both. A UI facet is instantiated
     * only for a plugin that is enabled, consented to, and whose engine facet loaded, so the UI is governed
     * by exactly the decision the engine facet is.
     *
     * A class named in BOTH lists is instantiated once, so a plugin whose two facets are one class holds its
     * state in ordinary fields. Two classes stay two objects, and keep failing independently: a UI facet that
     * throws is reported while the engine facet goes on loading.
     */
    val uiEntryPoints: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val minHostVersion: String? = null,
    val trusted: Boolean = true,
    /**
     * Ids of plugins this one works with but does not need (SPI 3.8.0). One that is installed and enabled
     * loads first, as if it were in [dependsOn], so this plugin can look up what it contributes; one that is
     * missing or turned off blocks nothing. The Plugins screen names the missing ones on this plugin's page and
     * offers to get them, so a feature that needs another plugin is one tap from working.
     *
     * The Dart plugin names the NDK plugin here: Flutter apps build without it, and only the plugins that ship
     * C code through `dart:ffi` need it.
     */
    val optionalDependsOn: List<String> = emptyList(),
) {
    /** The attribution id every contribution this plugin makes is tagged with. */
    val pluginId: PluginId get() = PluginId(id)
}
