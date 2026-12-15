package dev.ide.ui.ext

import androidx.compose.runtime.Applier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import dev.ide.plugin.ui.Overlay
import dev.ide.plugin.ui.Screen
import dev.ide.plugin.ui.ToolWindow
import dev.ide.plugin.ui.UiContext
import dev.ide.plugin.ui.UiHandle
import dev.ide.plugin.ui.UiRegistration
import dev.ide.ui.theme.colors.ColorAttribute
import dev.ide.platform.ServiceKey
import dev.ide.platform.ServiceLookup
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.icons.TreeIcon
import kotlinx.coroutines.CoroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import dev.ide.plugin.ui.UiPlugin as ExternalUiPlugin

/**
 * The bridge from an installed plugin's published UI facet (`plugin-ui-api`) onto the host's contribution
 * model: what the host ends up with for each contribution, and what the plugin's body sees when it renders.
 *
 * The bodies are composable, so each case resolves inside a headless composition (no UI surface, so no
 * Skiko). This is the half of the installed-UI path that needs the Compose compiler, which is why it lives
 * here rather than beside the loader tests in :ide-core.
 */
class ExternalUiPluginTest {

    /** A tool window's declaration survives the crossing, anchor and order included. */
    @Test
    fun toolWindowDeclarationIsCarriedOver() {
        val facet = facet { ui ->
            ui.toolWindow(
                ToolWindow(
                    id = "com.example.panel",
                    title = "Panel",
                    iconId = "sparkle",
                    anchor = dev.ide.plugin.ui.ToolWindowAnchor.BOTTOM,
                    order = 5,
                ) { },
            )
        }
        val scope = RecordingScope("com.example.x")

        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val contributed = scope.toolWindows.single()
        assertEquals("com.example.panel", contributed.id, "ids pass through verbatim, un-namespaced")
        assertEquals("Panel", contributed.title)
        assertEquals("sparkle", contributed.iconId)
        assertEquals(5, contributed.order)
        assertEquals(ToolWindowAnchor.BOTTOM, contributed.anchor)
    }

    /**
     * An editor language profile survives the crossing whole, the preprocessor prefix included. Without this
     * the published SPI had no way to color a new language at all: a plugin could register a whole
     * `LanguageBackend` and its files still opened as grey text while the user typed.
     */
    @Test
    fun editorLanguageDeclarationIsCarriedOver() {
        val facet = facet { ui ->
            ui.editorLanguage(
                dev.ide.plugin.ui.EditorLanguage(
                    id = "cpp",
                    suffixes = listOf(".cpp", ".h"),
                    syntax = dev.ide.plugin.ui.SyntaxStyle.C_FAMILY,
                    keywords = setOf("int", "return"),
                    lineComment = "//",
                    directivePrefix = "#",
                    order = 10,
                ),
            )
        }
        val scope = RecordingScope("com.example.ndk")

        facet.asUiPlugin("com.example.ndk").contributeUi(scope)

        val contributed = scope.editorLanguages.single()
        assertEquals("cpp", contributed.id)
        assertEquals(listOf(".cpp", ".h"), contributed.suffixes)
        assertEquals(SyntaxFamily.C_FAMILY, contributed.syntax)
        assertEquals(setOf("int", "return"), contributed.keywords)
        assertEquals("//", contributed.lineComment)
        assertEquals("#", contributed.directivePrefix)
        assertEquals(10, contributed.order)
        assertTrue(contributed.matches("main.cpp"), "the crossed profile must claim its own suffixes")
    }

    /**
     * A color attribute crosses whole, and the token mapping that points a scanner's output at it comes
     * with it.
     *
     * Together these are what stop a contributed language having to borrow: the shared scanners name their
     * token types for a brace language, so without the mapping a GLSL storage qualifier arrives as somebody
     * else's "annotation" and cannot be recolored on its own. The color conversion is asserted for the same
     * reason the file icon's is: the SPI carries `0xAARRGGBB` as a `Long`, and the naive `Color(long)` reads
     * those bytes as an sRGB pixel-format value instead.
     */
    @Test
    fun anAppThemeIsOfferedUnderThePluginsOwnIdAndAnUnreadableOneIsSkipped() {
        val facet = facet { ui ->
            ui.appTheme(dev.ide.plugin.ui.AppTheme(id = "Dune", name = "Dune", json = """{"seed":"#8A5A2B"}"""))
            ui.appTheme(dev.ide.plugin.ui.AppTheme(id = "broken", name = "Broken", json = "{}"))
        }
        val scope = RecordingScope("com.example.themes")

        facet.asUiPlugin("com.example.themes").contributeUi(scope)

        val theme = scope.appThemes.single()
        assertEquals("com.example.themes.dune", theme.id)
        assertEquals("Dune", theme.name)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF8A5A2B), theme.seed)
    }

    @Test
    fun aColorSchemeIsListedUnderThePluginsOwnIdAndAnUnreadableOneIsSkipped() {
        val facet = facet { ui ->
            ui.colorScheme(
                dev.ide.plugin.ui.ColorScheme(
                    id = "Midnight Blue",
                    name = "",
                    json = """{"name":"Midnight","dark":{"keyword":"#C678DD"},"light":{"keyword":{"fg":"#A626A4","bold":true}}}""",
                ),
            )
            ui.colorScheme(dev.ide.plugin.ui.ColorScheme(id = "broken", name = "Broken", json = "not json"))
        }
        val scope = RecordingScope("com.example.themes")

        facet.asUiPlugin("com.example.themes").contributeUi(scope)

        val scheme = scope.colorSchemes.single()
        assertEquals("plugin.com.example.themes.midnight-blue", scheme.id, "namespaced, so it cannot shadow a preset or a user's")
        assertEquals("Midnight", scheme.name, "a blank name takes the document's")
        assertEquals(androidx.compose.ui.graphics.Color(0xFFC678DD), scheme.dark["keyword"]?.foreground)
        assertEquals(true, scheme.light["keyword"]?.bold)
    }

    @Test
    fun colorAttributeAndItsTokenMappingAreCarriedOver() {
        val facet = facet { ui ->
            ui.colorAttribute(
                dev.ide.plugin.ui.ColorAttribute(
                    key = "glsl.qualifier",
                    title = "Storage qualifier",
                    group = "GLSL",
                    parent = dev.ide.plugin.ui.ColorAttributeKeys.KEYWORD,
                    darkColor = 0xFF4EC9B0,
                    lightColor = 0xFF267F6E,
                    bold = true,
                ),
            )
            ui.editorLanguage(
                dev.ide.plugin.ui.EditorLanguage(
                    id = "glsl",
                    suffixes = listOf(".glsl"),
                    tokenColorKeys = mapOf("ANNOTATION" to "glsl.qualifier", "NOT_A_TOKEN" to "glsl.qualifier"),
                ),
            )
        }
        val scope = RecordingScope("com.example.glsl")

        facet.asUiPlugin("com.example.glsl").contributeUi(scope)

        val attribute = scope.colorAttributes.single()
        assertEquals("glsl.qualifier", attribute.key)
        assertEquals("Storage qualifier", attribute.title)
        assertEquals("GLSL", attribute.group)
        assertEquals("keyword", attribute.parent)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF4EC9B0), attribute.defaultDark.foreground)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF267F6E), attribute.defaultLight.foreground)
        assertEquals(true, attribute.defaultDark.bold)
        // A flag the plugin did not set must cross as "no opinion", not as an explicit false: the host's
        // model is tri-state, and a false would stop the flag being inherited from `parent`.
        assertNull(attribute.defaultDark.italic)

        // A name that is not a token type is dropped rather than carried: the host would never consult it,
        // and a mapping that silently does nothing is worse than one that is not there.
        assertEquals(mapOf("ANNOTATION" to "glsl.qualifier"), scope.editorLanguages.single().tokenColorKeys)
    }

    /**
     * A file icon crosses as art plus the names that claim it, and the color arrives unchanged.
     *
     * The color is the part worth asserting: the SPI carries `0xAARRGGBB` as a `Long` (a published API
     * cannot name Compose's `Color`), and the naive `Color(long)` conversion silently reads it as an sRGB
     * pixel-format value rather than as those four bytes.
     */
    /** A New-menu template crosses with its gate and its files, and a refused name stays refused. */
    @Test
    fun newFileTemplateIsCarriedOver() {
        val facet = facet { ui ->
            ui.newFileTemplate(
                dev.ide.plugin.ui.NewFileTemplate(
                    id = "ndk.cppClass",
                    title = "C++ Class",
                    nameLabel = "Class name",
                    iconId = "ndk.cpp",
                    appliesTo = { dir -> dir.endsWith("/cpp") },
                    files = { _, name ->
                        require(name.first().isLetter()) { "starts with a letter" }
                        listOf(
                            dev.ide.plugin.ui.NewFileContent("$name.h", "#pragma once\n"),
                            dev.ide.plugin.ui.NewFileContent("$name.cpp", "#include \"$name.h\"\n"),
                        )
                    },
                ),
            )
        }
        val scope = RecordingScope("com.example.ndk")

        facet.asUiPlugin("com.example.ndk").contributeUi(scope)

        val template = scope.newFileTemplates.single()
        assertEquals("C++ Class", template.title)
        assertEquals("Class name", template.nameLabel)
        assertEquals(true, template.appliesTo("/p/app/src/main/cpp"))
        assertEquals(false, template.appliesTo("/p/app/src/main/java"))
        assertEquals(
            listOf("Widget.h" to "#pragma once\n", "Widget.cpp" to "#include \"Widget.h\"\n"),
            template.files("/p/app/src/main/cpp", "Widget"),
        )
        assertFailsWith<IllegalArgumentException> { template.files("/p", "2d") }
    }

    @Test
    fun aTemplatesKindsAreCarriedOverEachWithItsOwnFiles() {
        val facet = facet { ui ->
            ui.newFileTemplate(
                dev.ide.plugin.ui.NewFileTemplate(
                    id = "cs.file",
                    title = "C# File",
                    kinds = listOf(
                        dev.ide.plugin.ui.NewFileKind("class", "Class") { _, name ->
                            listOf(dev.ide.plugin.ui.NewFileContent("$name.cs", "class $name {}\n"))
                        },
                        dev.ide.plugin.ui.NewFileKind("interface", "Interface") { _, name ->
                            require(name.startsWith("I")) { "An interface name starts with I" }
                            listOf(dev.ide.plugin.ui.NewFileContent("$name.cs", "interface $name {}\n"))
                        },
                    ),
                ),
            )
        }
        val scope = RecordingScope("com.example.cs")

        facet.asUiPlugin("com.example.cs").contributeUi(scope)

        val template = scope.newFileTemplates.single()
        assertEquals(listOf("Class", "Interface"), template.kinds.map { it.label })
        assertEquals(listOf("Shape.cs" to "class Shape {}\n"), template.kinds[0].files("/p", "Shape"))
        assertEquals(listOf("IShape.cs" to "interface IShape {}\n"), template.kinds[1].files("/p", "IShape"))
        assertFailsWith<IllegalArgumentException> { template.kinds[1].files("/p", "Shape") }
        // What a caller that knows nothing of kinds gets: the first one.
        assertEquals(listOf("Shape.cs" to "class Shape {}\n"), template.files("/p", "Shape"))
    }

    @Test
    fun aTemplateWithoutKindsOffersNoChoice() {
        val template = dev.ide.plugin.ui.NewFileTemplate(id = "x", title = "X", files = { _, _ -> emptyList() })
        assertEquals(emptyList(), template.kinds)
        assertFailsWith<IllegalArgumentException> {
            dev.ide.plugin.ui.NewFileTemplate(id = "x", title = "X", kinds = emptyList())
        }
    }

    @Test
    fun fileIconDeclarationIsCarriedOver() {
        val facet = facet { ui ->
            ui.fileIcon(
                dev.ide.plugin.ui.FileIcon(
                    id = "ndk.cpp",
                    suffixes = listOf(".cpp", ".cc"),
                    badge = "C++",
                    color = 0xFF7C9CE8,
                ),
            )
        }
        val scope = RecordingScope("com.example.ndk")

        facet.asUiPlugin("com.example.ndk").contributeUi(scope)

        val (iconId, suffixes, icon) = scope.fileIcons.single()
        assertEquals("ndk.cpp", iconId)
        assertEquals(listOf(".cpp", ".cc"), suffixes)
        val badge = icon as TreeIcon.Badge
        assertEquals("C++", badge.text)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF7C9CE8), badge.color)
    }

    /** The host's manifest decides the attribution id, not what the facet says about itself. */
    @Test
    fun theHostsIdIsWhatTheFacetIsRegisteredUnder() {
        val facet = facet { ui -> registeredFor = ui.pluginId }
        val scope = RecordingScope("com.example.host")

        val bridged = facet.asUiPlugin("com.example.host")

        assertEquals("com.example.host", bridged.id)
        bridged.contributeUi(scope)
        assertEquals("com.example.host", registeredFor, "the facet's self-declared id must not be used")
    }

    /** Screens and overlays cross too, so a plugin's command can navigate to its own screen by id. */
    @Test
    fun screensAndOverlaysAreCarriedOver() {
        val facet = facet { ui ->
            ui.screen(Screen(id = "com.example.screen", title = "Details") { })
            ui.overlay(Overlay(id = "com.example.overlay") { })
        }
        val scope = RecordingScope("com.example.x")

        facet.asUiPlugin("com.example.x").contributeUi(scope)

        assertEquals("com.example.screen", scope.screens.single().id)
        assertEquals("Details", scope.screens.single().title)
        assertEquals("com.example.overlay", scope.overlays.single().id)
    }

    /** Disposing the handle the plugin was given removes the host-side registration. */
    @Test
    fun disposingTheHandleRemovesTheContribution() {
        var handle: UiHandle? = null
        val facet = facet { ui ->
            handle = ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { })
        }
        val scope = RecordingScope("com.example.x")

        facet.asUiPlugin("com.example.x").contributeUi(scope)
        assertEquals(0, scope.disposed)

        handle!!.dispose()

        assertEquals(1, scope.disposed, "the plugin's handle must dispose the host's registration")
    }

    /**
     * What a panel body sees: the narrow context, filled from the host's own. The published surface carries
     * no `IdeBackend`, so this is the whole of what a plugin can read about where the user is.
     */
    @Test
    fun theBodySeesTheHostsStateThroughTheNarrowContext() {
        var seen: UiContext? = null
        val facet = facet { ui ->
            ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { ctx ->
                seen = ctx
            })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        val host = FakeToolWindowContext(activeFilePath = "/stub/src/App.kt")

        composeOnce { scope.toolWindows.single().content(host) }

        val ctx = requireNotNull(seen)
        assertEquals("/stub/src/App.kt", ctx.activeFilePath)
        assertEquals("/stub", ctx.projectPath, "the open project's root, read off the host's backend")

        // The two operations a panel cannot do for itself land on the host.
        ctx.openFile("/stub/src/Other.kt", 42)
        ctx.openScreen("com.example.screen")
        assertEquals("/stub/src/Other.kt" to 42, host.opened)
        assertEquals("com.example.screen", host.navigatedTo)
    }

    /**
     * A panel resolves the service its own engine facet registered, through the key both halves share.
     *
     * This is the alternative to the two facets meeting in a shared `object`: the container holds the
     * instance, so it is scoped and disposed rather than living as a static for as long as the plugin's
     * classloader does. The host never names the service's type, so nothing about it becomes part of the SPI.
     */
    @Test
    fun theBodyResolvesItsOwnPluginsServiceThroughTheNarrowContext() {
        var seen: UiContext? = null
        val facet = facet { ui ->
            ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { ctx ->
                seen = ctx
            })
        }
        val scope = RecordingScope("com.example.x")
        val chat = Chat()
        facet.asUiPlugin("com.example.x", lookupOf(CHAT to chat)).contributeUi(scope)

        composeOnce { scope.toolWindows.single().content(FakeToolWindowContext(activeFilePath = null)) }

        val ctx = requireNotNull(seen)
        assertSame(chat, ctx.service(CHAT), "the panel gets the instance its engine facet registered")
        assertNull(ctx.service(ABSENT), "a key nothing registered answers null rather than throwing")
    }

    /**
     * A host that wired no container answers nothing, which is the preview and test case. Null is the normal
     * answer rather than a failure, so a panel handles it by rendering its empty state.
     */
    @Test
    fun aFacetBridgedWithNoLookupResolvesNothing() {
        var seen: UiContext? = null
        val facet = facet { ui ->
            ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { ctx ->
                seen = ctx
            })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        composeOnce { scope.toolWindows.single().content(FakeToolWindowContext(activeFilePath = null)) }

        assertNull(requireNotNull(seen).service(CHAT))
    }

    /** An overlay is app-wide, so its active file is the focused editor's, the same tab [UiContext.activeEditor] answers. */
    @Test
    fun anOverlaySeesTheFocusedEditorsFile() {
        var seen: UiContext? = null
        val facet = facet { ui -> ui.overlay(Overlay("id") { ctx -> seen = ctx }) }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        composeOnce { scope.overlays.single().content(FakeOverlayContext()) }
        val ctx = requireNotNull(seen)
        assertNull(ctx.activeFilePath, "no editor is open yet")
        assertEquals("/stub", ctx.projectPath)

        val registration = EditorControls.install(focusing(RecordingKeyHost("hello")))
        try {
            assertEquals("/p/App.kt", ctx.activeFilePath)
            assertEquals(ctx.activeFilePath, ctx.activeEditor()?.path)
        } finally {
            registration.dispose()
        }
        assertNull(ctx.activeFilePath, "the editor screen closed")
    }

    /** A panel context kept from before a file was opened still answers the file focused now, not the stale null. */
    @Test
    fun aPanelContextKeptFromBeforeAFileOpenedAnswersTheFocusedFile() {
        var seen: UiContext? = null
        val facet = facet { ui ->
            ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { ctx -> seen = ctx })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        composeOnce { scope.toolWindows.single().content(FakeToolWindowContext(activeFilePath = null)) }
        val ctx = requireNotNull(seen)

        val registration = EditorControls.install(focusing(RecordingKeyHost("hello")))
        try {
            assertEquals("/p/App.kt", ctx.activeFilePath)
        } finally {
            registration.dispose()
        }
    }

    private fun focusing(host: EditorControl) = object : EditorControls.Provider {
        override fun active(): EditorControl = host
        override fun forPath(path: String): EditorControl? = host.takeIf { path == it.path }
    }

    // ---- the two Compose-bearing editor surfaces ----

    /** An anchored-widget layer crosses with its id, order, predicate, and each widget's anchor mapped. */
    @Test
    fun editorLayerWidgetsAndAnchorsAreCarriedOver() {
        val facet = facet { ui ->
            ui.editorLayer(
                dev.ide.plugin.ui.EditorLayer(
                    id = "com.example.lens",
                    order = 42,
                    appliesTo = { it.endsWith(".kt") },
                ) {
                    listOf(
                        dev.ide.plugin.ui.EditorWidget(
                            dev.ide.plugin.ui.EditorAnchor.AboveLine(7), key = "lens-7",
                        ) {},
                        dev.ide.plugin.ui.EditorWidget(
                            dev.ide.plugin.ui.EditorAnchor.AtOffset(120), key = "mark-120",
                        ) {},
                        dev.ide.plugin.ui.EditorWidget(
                            dev.ide.plugin.ui.EditorAnchor.AfterLine(3), key = "note-3",
                        ) {},
                    )
                },
            )
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val layer = scope.editorLayers.single()
        assertEquals("com.example.lens", layer.id)
        assertEquals(42, layer.order)
        assertTrue(layer.appliesTo("/p/App.kt"))
        assertTrue(!layer.appliesTo("/p/App.java"))

        var widgets: List<EditorWidget> = emptyList()
        composeOnce { widgets = layer.widgets(FakeLayerContext()) }

        assertEquals(listOf("lens-7", "mark-120", "note-3"), widgets.map { it.key })
        assertEquals(7, (widgets[0].anchor as EditorAnchor.AboveLine).line)
        assertEquals(120, (widgets[1].anchor as EditorAnchor.AtOffset).offset)
        assertEquals(3, (widgets[2].anchor as EditorAnchor.AfterLine).line)
    }

    /** What a layer's producer sees: the live buffer, the viewport, the caret, and the file as the active one. */
    @Test
    fun theLayerProducerSeesTheLiveBufferAndTheViewport() {
        var seen: dev.ide.plugin.ui.EditorLayerContext? = null
        val facet = facet { ui ->
            ui.editorLayer(dev.ide.plugin.ui.EditorLayer("id") { ctx -> seen = ctx; emptyList() })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        composeOnce { scope.editorLayers.single().widgets(FakeLayerContext()) }

        val ctx = requireNotNull(seen)
        assertEquals("/stub/src/App.kt", ctx.path)
        assertEquals("/stub/src/App.kt", ctx.activeFilePath, "the decorated file is the active one")
        assertEquals("half-typed", ctx.text)
        assertEquals(10..20, ctx.visibleLines)
        assertEquals(4, ctx.caretOffset)
        assertEquals("/stub", ctx.projectPath)
    }

    /** A painter crosses with its depth mapped, and its body receives the host's geometry. */
    @Test
    fun editorPainterDeclarationAndGeometryAreCarriedOver() {
        var seenTextLeft = -1f
        var seenLineTop = -1f
        val facet = facet { ui ->
            ui.editorPainter(
                dev.ide.plugin.ui.EditorPainter(
                    id = "com.example.blame",
                    order = 5,
                    layer = dev.ide.plugin.ui.EditorPaintLayer.AboveText,
                    appliesTo = { it.endsWith(".kt") },
                ) { ctx ->
                    seenTextLeft = ctx.textLeft
                    seenLineTop = ctx.lineTop(2)
                },
            )
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val painter = scope.editorPainters.single()
        assertEquals("com.example.blame", painter.id)
        assertEquals(5, painter.order)
        assertEquals(EditorPaintLayer.AboveText, painter.layer, "the published depth maps to the internal one")
        // Every published depth has an internal one of the same name: a new layer cannot be left unmapped.
        assertEquals(dev.ide.plugin.ui.EditorPaintLayer.entries.map { it.name }, EditorPaintLayer.entries.map { it.name })
        assertTrue(painter.appliesTo("/p/App.kt"))

        // The paint body runs against a DrawScope, so drive it the way the editor's draw does.
        val bitmap = androidx.compose.ui.graphics.ImageBitmap(8, 8)
        androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
            androidx.compose.ui.unit.Density(1f),
            androidx.compose.ui.unit.LayoutDirection.Ltr,
            androidx.compose.ui.graphics.Canvas(bitmap),
            androidx.compose.ui.geometry.Size(8f, 8f),
        ) {
            painter.paint(this, FakePaintContext())
        }

        assertEquals(48f, seenTextLeft)
        assertEquals(46f, seenLineTop, "geometry comes from the host, not recomputed by the plugin")
    }

    /** A panel's context finds the open editors, and the handle it gets drives the host's editor. */
    @Test
    fun aPanelReachesTheOpenEditorsThroughItsContext() {
        var seen: UiContext? = null
        val facet = facet { ui ->
            ui.toolWindow(ToolWindow("id", "Title", "sparkle", dev.ide.plugin.ui.ToolWindowAnchor.LEFT) { ctx -> seen = ctx })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        composeOnce { scope.toolWindows.single().content(FakeToolWindowContext(activeFilePath = null)) }
        val ctx = requireNotNull(seen)
        assertNull(ctx.activeEditor(), "no screen has installed its tabs yet")

        val host = RecordingKeyHost("hello")
        val registration = EditorControls.install(
            object : EditorControls.Provider {
                override fun active(): EditorControl = host
                override fun forPath(path: String): EditorControl? = host.takeIf { path == it.path }
            },
        )
        try {
            val editor = requireNotNull(ctx.activeEditor())
            assertEquals("/p/App.kt", editor.path)
            editor.editGroup { editor.replaceText(0, 1, "J") }
            editor.moveCaret(3)
            assertEquals("Jello", editor.text)
            assertEquals(listOf("group", "replace 0 1 'J'", "select 3 3"), host.calls)
            assertNotNull(ctx.editorFor("/p/App.kt"))
            assertNull(ctx.editorFor("/p/Other.kt"))
        } finally {
            registration.dispose()
        }
    }

    /** A key handler crosses with its claim and caret shape, and its body acts on the editor through the host. */
    @Test
    fun editorKeyHandlerCarriesTheKeyAndActsThroughTheHost() {
        var seen: dev.ide.plugin.ui.EditorKeyEvent? = null
        val facet = facet { ui ->
            ui.editorKeyHandler(
                dev.ide.plugin.ui.EditorKeyHandler(
                    id = "com.example.vim",
                    order = 3,
                    appliesTo = { it.endsWith(".kt") },
                    caretShape = { dev.ide.plugin.ui.EditorCaretShape.Block },
                ) { key, editor ->
                    seen = key
                    editor.editGroup { editor.replaceText(0, 1, "") }
                    editor.select(editor.anchorOffset, editor.caretOffset + 2)
                    key.text == "x"
                },
            )
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val handler = scope.editorKeyHandlers.single()
        assertEquals("com.example.vim", handler.id)
        assertEquals(3, handler.order)
        assertTrue(handler.appliesTo("/p/App.kt"))
        assertEquals(EditorKeyCaret.Block, handler.caretShape("/p/App.kt"))

        val host = RecordingKeyHost("xyz")
        val took = handler.onKey(EditorKeyInput("X", "x", ctrl = false, shift = false, alt = false, meta = false), host)
        assertTrue(took)
        assertEquals("X", seen?.key)
        assertEquals("x", seen?.text)
        assertEquals("yz", host.text, "the edit went through the host")
        assertEquals(listOf("group", "replace 0 1 ''", "select 0 2"), host.calls)
    }

    private class RecordingKeyHost(override var text: String) : EditorKeyHost {
        val calls = mutableListOf<String>()
        override val path = "/p/App.kt"
        override var caretOffset = 0
        override var anchorOffset = 0
        override val visibleLines = 0..10
        override val backend: dev.ide.ui.backend.IdeBackend get() = error("not used")
        override fun setSelection(anchor: Int, caret: Int) { calls += "select $anchor $caret"; anchorOffset = anchor; caretOffset = caret }
        override fun replaceText(start: Int, end: Int, newText: String) {
            calls += "replace $start $end '$newText'"
            text = text.substring(0, start) + newText + text.substring(end)
        }
        override fun editGroup(block: () -> Unit) { calls += "group"; block() }
        override fun undo() = false
        override fun redo() = false
        override fun runCommand(id: String) = false
        override fun openFile(path: String, offset: Int) {}
        override fun openScreen(id: String) { calls += "screen $id" }
        override val isOpen = true
        override val revision = 0
        override val readOnly = false
        override fun scrollToLine(line: Int) {}
        override fun focus() {}
        override fun addChangeListener(listener: (EditorControlChange) -> Unit) = Registration { }
    }

    /** A contributed view mode crosses whole, including the claim that makes a file open into it. */
    @Test
    fun viewModeDeclarationAndItsClaimAreCarriedOver() {
        val facet = facet { ui ->
            ui.viewMode(
                dev.ide.plugin.ui.EditorViewMode(
                    id = "com.example.scene",
                    label = "Scene",
                    iconId = "layers",
                    order = 7,
                    appliesTo = { it.endsWith(".scene") },
                    isDefault = { it.endsWith(".scene") },
                ) { },
            )
        }
        val scope = RecordingScope("com.example.x")

        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val mode = scope.viewModes.single()
        assertEquals("com.example.scene", mode.id)
        assertEquals("Scene", mode.label)
        assertEquals("layers", mode.iconId)
        assertEquals(7, mode.order)
        assertTrue(mode.appliesTo("/p/Level.scene"))
        assertTrue(!mode.appliesTo("/p/App.kt"))
        assertTrue(mode.isDefault("/p/Level.scene"), "the file kind claim survives the crossing")
        assertTrue(!mode.isDefault("/p/App.kt"))
    }

    /** What a pane sees, and that its edits go back into the tab's one shared buffer. */
    @Test
    fun theViewModeBodySeesTheLiveBufferAndWritesThroughToIt() {
        var seen: dev.ide.plugin.ui.EditorViewModeContext? = null
        val facet = facet { ui ->
            ui.viewMode(dev.ide.plugin.ui.EditorViewMode("id", "Scene") { ctx -> seen = ctx })
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        val host = FakeViewModeContext()

        composeOnce { scope.viewModes.single().content(host) }

        val ctx = requireNotNull(seen)
        assertEquals("/stub/src/Level.scene", ctx.path)
        assertEquals("/stub/src/Level.scene", ctx.activeFilePath, "the pane's file is the active one")
        assertEquals("{\"x\":1}", ctx.text)
        assertEquals(3, ctx.caretOffset)
        assertEquals("/stub", ctx.projectPath)

        ctx.replaceText(1, 4, "\"y\"")
        assertEquals(listOf(Triple(1, 4, "\"y\"")), host.edits, "an edit lands on the tab's shared buffer")

        ctx.openScreen("com.example.scene.settings")
        assertEquals("com.example.scene.settings", host.navigatedTo, "openScreen reaches the IDE, not a no-op")
    }

    /** A key handler can open its own screen (a Vim plugin's `:help`); it used to be silently dropped. */
    @Test
    fun aKeyHandlerCanOpenAScreen() {
        val facet = facet { ui ->
            ui.editorKeyHandler(
                dev.ide.plugin.ui.EditorKeyHandler(id = "com.example.vim") { _, editor ->
                    editor.openScreen("com.example.vim.help")
                    true
                },
            )
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        val host = RecordingKeyHost("abc")
        scope.editorKeyHandlers.single().onKey(EditorKeyInput("F1", null, ctrl = false, shift = false, alt = false, meta = false), host)
        assertEquals(listOf("screen com.example.vim.help"), host.calls)
    }

    /** A preview pane's declaration, including the predicate that decides which files it claims. */
    @Test
    fun editorPreviewDeclarationIsCarriedOver() {
        val facet = facet { ui ->
            ui.editorPreview(
                dev.ide.plugin.ui.EditorPreview(
                    id = "com.example.scene",
                    title = "Scene",
                    appliesTo = { it.endsWith(".scene.kt") },
                ) { },
            )
        }
        val scope = RecordingScope("com.example.x")

        facet.asUiPlugin("com.example.x").contributeUi(scope)

        val contributed = scope.editorPreviews.single()
        assertEquals("com.example.scene", contributed.id)
        assertEquals("Scene", contributed.title)
        assertTrue(contributed.appliesTo("/p/Level.scene.kt"))
        assertTrue(!contributed.appliesTo("/p/Level.kt"))
    }

    /**
     * What a preview body sees: the file, the LIVE buffer rather than the file on disk, and a way to report
     * problems back into the host's chip.
     */
    @Test
    fun thePreviewBodySeesTheLiveBufferAndCanReportProblems() {
        var seen: dev.ide.plugin.ui.EditorPreviewContext? = null
        val facet = facet { ui ->
            ui.editorPreview(
                dev.ide.plugin.ui.EditorPreview("id", "Scene", { true }) { ctx -> seen = ctx },
            )
        }
        val scope = RecordingScope("com.example.x")
        facet.asUiPlugin("com.example.x").contributeUi(scope)
        val host = FakePreviewContext(path = "/stub/src/Level.scene.kt", text = "half-typed", dark = true)

        composeOnce { scope.editorPreviews.single().content(host) }

        val ctx = requireNotNull(seen)
        assertEquals("/stub/src/Level.scene.kt", ctx.path)
        assertEquals("/stub/src/Level.scene.kt", ctx.activeFilePath, "the previewed file is the active one")
        assertEquals("half-typed", ctx.text)
        assertTrue(ctx.dark)
        assertEquals("/stub", ctx.projectPath)

        ctx.reportProblems(listOf("no scene root"))
        assertEquals(listOf("no scene root"), host.reported)
    }

    // --- fixtures ----------------------------------------------------------------------------------

    private var registeredFor: String? = null

    /** An installed plugin's UI facet, defined by what it registers. */
    private fun facet(contribute: (UiRegistration) -> Unit): ExternalUiPlugin = object : ExternalUiPlugin {
        // Deliberately not the id the host is told: the tests check which one wins.
        override val id = "com.example.self-declared"
        override fun contribute(ui: UiRegistration) = contribute(ui)
    }

    private fun lookupOf(vararg entries: Pair<ServiceKey<*>, Any>): ServiceLookup = object : ServiceLookup {
        private val byId = entries.associate { (key, value) -> key.id to value }
        override fun <T : Any> getService(key: ServiceKey<T>): T =
            getServiceOrNull(key) ?: error("no service is registered for '${key.id}'")

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getServiceOrNull(key: ServiceKey<T>): T? = byId[key.id] as T?
    }

    private class FakeToolWindowContext(
        override val activeFilePath: String?,
        override val backend: IdeBackend = StubBackend(),
    ) : ToolWindowContext {
        var opened: Pair<String, Int>? = null
        var navigatedTo: String? = null
        override fun openFile(path: String, offset: Int) { opened = path to offset }
        override fun openScreen(id: String) { navigatedTo = id }
    }

    private class FakeOverlayContext(override val backend: IdeBackend = StubBackend()) : OverlayContext

    private class FakeViewModeContext : ViewModeContext {
        val edits = mutableListOf<Triple<Int, Int, String>>()
        var navigatedTo: String? = null
        override fun openScreen(id: String) { navigatedTo = id }
        override val backend: IdeBackend = StubBackend()
        override val filePath = "/stub/src/Level.scene"
        override val text = "{\"x\":1}"
        override val caretOffset = 3
        override fun replaceText(start: Int, end: Int, newText: String) {
            edits += Triple(start, end, newText)
        }
    }

    private class FakeLayerContext : EditorLayerContext {
        override val path = "/stub/src/App.kt"
        override val text = "half-typed"
        override val visibleLines = 10..20
        override val caretOffset = 4
        override val backend: IdeBackend = StubBackend()
    }

    private class FakePaintContext : EditorPaintContext {
        override val path = "/stub/src/App.kt"
        override val visibleLines = 0..9
        override val lineCount = 10
        override val lineHeight = 20f
        override val charWidth = 8f
        override val gutterWidth = 40f
        override val textLeft = 48f
        override fun lineTop(line: Int) = 6f + line * 20f
        override fun xOf(offset: Int) = 48f + offset * 8f
        override fun lineOf(offset: Int) = offset / 10
        override fun lineRange(line: Int) = (line * 10)..(line * 10 + 9)
        override fun isHidden(line: Int) = false
    }

    private class FakePreviewContext(
        override val path: String,
        override val text: String,
        override val dark: Boolean = false,
        override val backend: IdeBackend = StubBackend(),
    ) : EditorPreviewContext {
        var reported: List<String> = emptyList()
        override fun reportProblems(problems: List<String>) { reported = problems }
    }

    /** A [UiContributionScope] that records what the bridge hands it. */
    private class RecordingScope(override val pluginId: String) : UiContributionScope {
        val toolWindows = mutableListOf<ToolWindowContribution>()
        val screens = mutableListOf<ScreenContribution>()
        val overlays = mutableListOf<OverlayContribution>()
        val editorPreviews = mutableListOf<EditorPreviewContribution>()
        val viewModes = mutableListOf<EditorViewModeContribution>()
        val editorLayers = mutableListOf<EditorLayerContribution>()
        val editorPainters = mutableListOf<EditorPainterContribution>()
        val editorLanguages = mutableListOf<EditorLanguageProfile>()
        val colorAttributes = mutableListOf<ColorAttribute>()
        val fileIcons = mutableListOf<Triple<String, List<String>, TreeIcon>>()
        val newFileTemplates = mutableListOf<NewFileTemplateContribution>()
        override fun newFileTemplate(template: NewFileTemplateContribution): Registration {
            newFileTemplates += template
            return Registration { newFileTemplates.remove(template) }
        }
        var disposed = 0
            private set

        private fun handle() = Registration { disposed++ }

        override fun action(action: UiHostAction) = handle()
        override fun toolWindow(toolWindow: ToolWindowContribution) = handle().also { toolWindows += toolWindow }
        override fun screen(screen: ScreenContribution) = handle().also { screens += screen }
        override fun viewMode(mode: EditorViewModeContribution) = handle().also { viewModes += mode }
        override fun overlay(overlay: OverlayContribution) = handle().also { overlays += overlay }
        override fun tabDecoration(decoration: TabDecorationContribution) = handle()
        override fun treeIcon(iconId: String, icon: TreeIcon) = handle()
        override fun editorLanguage(profile: EditorLanguageProfile) =
            handle().also { editorLanguages += profile }

        override fun colorAttribute(attribute: ColorAttribute) =
            handle().also { colorAttributes += attribute }

        val colorSchemes = mutableListOf<dev.ide.ui.theme.colors.EditorColorScheme>()

        override fun colorScheme(scheme: dev.ide.ui.theme.colors.EditorColorScheme) =
            handle().also { colorSchemes += scheme }

        val appThemes = mutableListOf<dev.ide.ui.theme.colors.ContributedAppTheme>()

        override fun appTheme(theme: dev.ide.ui.theme.colors.ContributedAppTheme) =
            handle().also { appThemes += theme }

        override fun fileIcon(iconId: String, suffixes: List<String>, icon: TreeIcon) =
            handle().also { fileIcons += Triple(iconId, suffixes, icon) }
        override fun editorPreview(preview: EditorPreviewContribution) =
            handle().also { editorPreviews += preview }

        override fun editorLayer(layer: EditorLayerContribution) =
            handle().also { editorLayers += layer }

        override fun editorPainter(painter: EditorPainterContribution) =
            handle().also { editorPainters += painter }

        val editorKeyHandlers = mutableListOf<EditorKeyHandlerContribution>()

        override fun editorKeyHandler(handler: EditorKeyHandlerContribution) =
            handle().also { editorKeyHandlers += handler }
    }

    // --- headless composition harness (no UI) ---

    private val recomposers = ArrayList<Recomposer>()

    @AfterTest fun tearDown() {
        recomposers.forEach { it.cancel() }
    }

    private fun composeOnce(content: @Composable () -> Unit) {
        val recomposer = Recomposer(CoroutineScope(BroadcastFrameClock()).coroutineContext)
        recomposers += recomposer
        val composition = Composition(UnitApplier, recomposer)
        composition.setContent(content)
        composition.dispose()
    }

    private object UnitApplier : Applier<Unit> {
        override val current: Unit get() = Unit
        override fun down(node: Unit) {}
        override fun up() {}
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun clear() {}
    }
}

/** Stands in for whatever a plugin registers: the host never names this type, it only hands it back. */
private class Chat

private val CHAT = ServiceKey<Chat>("com.example.chat")
private val ABSENT = ServiceKey<Chat>("com.example.absent")
