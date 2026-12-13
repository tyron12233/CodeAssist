// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.plugin

/**
 * The vocabulary of [PluginManifest.capabilities]: what a plugin says it does, shown to the user at the
 * consent gate before it is allowed to run.
 *
 * Declared rather than enforced. An installed plugin runs in the IDE's process under its UID, so this is a
 * description, not a sandbox, and the manifest's list is only as honest as its author. What it can be held to
 * is consistency: a capability the plugin has no facet to deliver is one the user was shown for nothing, and
 * a spelling the IDE does not know is shown verbatim, which is worse than useless on a consent screen.
 * [KNOWN], [NEEDS_UI_FACET] and [NEEDS_ENGINE_FACET] are what the editor checks a manifest against.
 *
 * The ids are strings in TOML, so the constants here exist for the code that reads them, not for the manifest
 * that writes them.
 */
object PluginCapabilities {

    /** Contributes a command to the palette or a menu. Engine facet. */
    const val UI_ACTION = "ui.action"

    /** Contributes a category to Settings. Engine facet. */
    const val UI_SETTINGS_PAGE = "ui.settingsPage"

    /** Contributes an action at the caret in the editor. Engine facet. */
    const val UI_EDITOR_ACTION = "ui.editorAction"

    /**
     * Binds a keyboard shortcut ([dev.ide.plugin.keymap.KeyBinding]).
     *
     * Worth declaring because a shortcut is a scarce shared resource: a plugin taking one takes it from
     * whatever had it, and the user cannot tell which plugin claimed a key without being told. Engine facet.
     */
    const val UI_KEY_BINDING = "ui.keyBinding"

    /** Contributes a dockable panel. UI facet. */
    const val UI_TOOL_WINDOW = "ui.toolWindow"

    /** Contributes a full screen. UI facet. */
    const val UI_SCREEN = "ui.screen"

    /** Contributes a layer drawn over every screen. UI facet. */
    const val UI_OVERLAY = "ui.overlay"

    /** Adds steps to the user's builds (a build plugin, or a build system of its own). Engine facet. */
    const val BUILD_TASK = "build.task"

    /** Generates source code into the user's modules at build time. Engine facet. */
    const val BUILD_SOURCE_GENERATOR = "build.sourceGenerator"

    /** Adds a row to the Run picker, and runs it. Engine facet. */
    const val BUILD_RUN_TASK = "build.runTask"

    /**
     * Teaches the editor a language: a `LanguageBackend` (parse, resolve, complete, diagnose) and the file
     * extensions that route to it. Engine facet.
     */
    const val LANG_BACKEND = "lang.backend"

    /**
     * Runs a Language Server Protocol server (`platform.languageServer`): a separate program the IDE starts
     * and talks to for a language's errors, completion, navigation and rename. Engine facet. Since SPI 3.3.0.
     */
    const val LANG_SERVER = "lang.server"

    /**
     * Contributes a kind of module: a `ModuleType`, its default source-set layout, and the project templates
     * that scaffold one. This is what a plugin for a language whose projects are not laid out like a JVM
     * module declares. Engine facet.
     */
    const val MODEL_MODULE_TYPE = "model.moduleType"

    /**
     * Attaches its own configuration to the user's modules: a `Facet` plus the `FacetCodec` that persists it
     * as a `module.toml` table. Engine facet.
     */
    const val MODEL_FACET = "model.facet"

    /**
     * Adds libraries, BOMs and Maven repositories to the user's modules (`dev.ide.model.ModuleDependencies`),
     * which changes their build files and what their code compiles against. Engine facet. Since SPI 3.4.0.
     */
    const val MODEL_DEPENDENCIES = "model.dependencies"

    /** Reads the files in the user's projects. */
    const val FS_READ = "fs.read"

    /** Changes the files in the user's projects. */
    const val FS_WRITE = "fs.write"

    /** Makes network requests. */
    const val NET = "net"

    /** Contributes a preview pane for a file kind the IDE has none for. UI facet. */
    const val UI_EDITOR_PREVIEW = "ui.editorPreview"

    /**
     * Marks up the text of the user's files: tinted ranges, gutter glyphs, inlays
     * ([dev.ide.plugin.editor.EditorDecorationProvider]). Worth showing plainly because it is the one
     * contribution that changes how the user's own code LOOKS, on every file it claims, rather than adding a
     * surface they choose to open. Engine facet.
     */
    const val UI_EDITOR_DECORATION = "ui.editorDecoration"

    /**
     * Places composables inside the code editor at document positions
     * ([dev.ide.plugin.ui.EditorLayer]): a hover card, an inline button, a code-lens row. UI facet.
     */
    const val UI_EDITOR_LAYER = "ui.editorLayer"

    /**
     * Draws into the code editor's canvas ([dev.ide.plugin.ui.EditorPainter]).
     *
     * Named separately from [UI_EDITOR_LAYER] because it is the one thing a plugin can do that runs in the
     * IDE's draw phase on every frame: a painter is what a plugin declares when its marks are pixels of its
     * own rather than the theme's, and it is the contribution most able to make the editor feel slow. UI facet.
     */
    const val UI_EDITOR_PAINTER = "ui.editorPainter"

    /**
     * Handles keys typed in the code editor before the editor does ([dev.ide.plugin.ui.EditorKeyHandler]):
     * a modal editing scheme such as Vim's.
     *
     * Worth showing on its own because a handler is called with every key the user presses in the editor, the
     * text of what they type included, and can stop any of them from reaching the buffer. UI facet.
     */
    const val UI_EDITOR_KEYS = "ui.editorKeys"

    /**
     * Reads and changes the code in the user's open editors whenever it likes, through an
     * [dev.ide.plugin.ui.EditorHandle] (`UiContext.activeEditor()` / `editorFor()`): a panel that rewrites the
     * selection, a collaborative session applying remote edits, an assistant writing into the file.
     *
     * Broader than [UI_EDITOR_ACTION], whose edits happen only when the user runs the action, so it is shown on its
     * own. UI facet.
     */
    const val UI_EDITOR_CONTROL = "ui.editorControl"

    /**
     * Teaches the editor to color, comment and indent a language ([dev.ide.plugin.ui.EditorLanguage]).
     *
     * Declared by a plugin adding a language, and worth showing the user because a profile may also claim a
     * suffix the IDE already colors and take that language's appearance over. UI facet.
     */
    const val UI_EDITOR_LANGUAGE = "ui.editorLanguage"

    /**
     * Adds entries to the editor's color scheme ([dev.ide.plugin.ui.ColorAttribute]).
     *
     * Declared by a plugin that gives its language's own constructs colors the user can set. Worth showing
     * because registering an attribute under a key the IDE already uses replaces that entry's defaults, the
     * same way a language profile may take a built-in suffix over: a user's own overrides still win, but the
     * unmodified appearance of a built-in language is something a plugin can change. UI facet.
     */
    const val UI_COLOR_ATTRIBUTE = "ui.colorAttribute"

    /**
     * Ships whole editor color schemes (`dev.ide.plugin.ui.ColorScheme`), listed beside the presets. Read-only
     * and applied only when the user picks one, so it changes nothing by itself. UI facet. Since SPI 3.4.0.
     */
    const val UI_COLOR_SCHEME = "ui.colorScheme"

    /**
     * Ships whole app themes (`dev.ide.plugin.ui.AppTheme`), the Material colors of the IDE's interface,
     * offered as Accent choices. Applied only when the user picks one. UI facet. Since SPI 3.4.0.
     */
    const val UI_APP_THEME = "ui.appTheme"

    /**
     * Adds kinds of file to the file tree's New menu (`dev.ide.plugin.ui.NewFileTemplate`), whose content the
     * plugin writes. UI facet. Since SPI 3.1.0.
     */
    const val UI_NEW_FILE_TEMPLATE = "ui.newFileTemplate"

    /**
     * Runs the code in the user's project, inside the IDE, on the interpreter.
     *
     * The one capability here that is about the user's own code rather than the IDE's surfaces, which is why
     * it is worth showing plainly: a plugin declaring it executes what the user wrote (a preview of a scene, a
     * framework's entry point) rather than only reading it. Interpreted code is held to the project's preview
     * sandbox by default, and the plugin itself is not sandboxed at all, so this says what the plugin does,
     * not what it is prevented from doing. Engine facet.
     */
    const val INTERP_RUN = "interp.run"

    /**
     * Gives the IDE's AI agent tools (`dev.ide.agent.AGENT_TOOL_EP`): the plugin's code runs whenever the model
     * calls one. A tool that changes anything is still approved by the user per call. Engine facet.
     */
    const val AGENT_TOOL = "agent.tool"

    /** Adds to the AI agent's prompt (`dev.ide.agent.AGENT_CONTEXT_EP`). Engine facet. */
    const val AGENT_CONTEXT = "agent.context"

    /**
     * Adds AI model providers (`dev.ide.agent.LLM_PROVIDER_EP`). A provider is sent every prompt it completes,
     * the user's code included, which is the part worth deciding about. Engine facet.
     */
    const val AGENT_PROVIDER = "agent.provider"

    /** Every capability this build understands. A manifest naming anything else is flagged as a typo. */
    val KNOWN: Set<String> = linkedSetOf(
        UI_ACTION, UI_SETTINGS_PAGE, UI_EDITOR_ACTION, UI_KEY_BINDING,
        UI_TOOL_WINDOW, UI_SCREEN, UI_OVERLAY, UI_EDITOR_PREVIEW, UI_EDITOR_DECORATION,
        UI_EDITOR_LAYER, UI_EDITOR_PAINTER, UI_EDITOR_KEYS, UI_EDITOR_CONTROL, UI_EDITOR_LANGUAGE, UI_COLOR_ATTRIBUTE,
        UI_NEW_FILE_TEMPLATE, UI_COLOR_SCHEME, UI_APP_THEME,
        BUILD_TASK, BUILD_SOURCE_GENERATOR, BUILD_RUN_TASK,
        LANG_BACKEND, LANG_SERVER, MODEL_MODULE_TYPE, MODEL_FACET, MODEL_DEPENDENCIES,
        INTERP_RUN, AGENT_TOOL, AGENT_CONTEXT, AGENT_PROVIDER,
        FS_READ, FS_WRITE, NET,
    )

    /** Capabilities only a [PluginManifest.uiEntryPoints] class can deliver: they are Compose contributions. */
    val NEEDS_UI_FACET: Set<String> = linkedSetOf(
        UI_TOOL_WINDOW, UI_SCREEN, UI_OVERLAY, UI_EDITOR_PREVIEW, UI_EDITOR_LAYER, UI_EDITOR_PAINTER,
        UI_EDITOR_KEYS, UI_EDITOR_CONTROL, UI_EDITOR_LANGUAGE, UI_COLOR_ATTRIBUTE, UI_NEW_FILE_TEMPLATE,
        UI_COLOR_SCHEME, UI_APP_THEME,
    )

    /**
     * Capabilities only a [PluginManifest.entryPoints] class can deliver: they are registrations against
     * extension points, which is the engine facet's half of the SPI.
     *
     * The file and network ones are in neither set on purpose. Either facet can read a file or open a socket,
     * so there is nothing about the manifest that makes declaring one inconsistent.
     */
    val NEEDS_ENGINE_FACET: Set<String> = linkedSetOf(
        UI_ACTION, UI_SETTINGS_PAGE, UI_EDITOR_ACTION, UI_EDITOR_DECORATION, UI_KEY_BINDING,
        BUILD_TASK, BUILD_SOURCE_GENERATOR, BUILD_RUN_TASK,
        LANG_BACKEND, LANG_SERVER, MODEL_MODULE_TYPE, MODEL_FACET,
        // The interpreter is resolved through `PluginRegistration.appServices`, which only an engine facet
        // has. A UI facet reaches it the way it reaches everything else: through its own engine facet.
        INTERP_RUN,
        AGENT_TOOL, AGENT_CONTEXT, AGENT_PROVIDER,
    )
}
