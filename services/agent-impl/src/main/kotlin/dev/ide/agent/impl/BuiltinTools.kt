package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentTool
import dev.ide.agent.AgentWorkspace
import dev.ide.agent.ContentPart
import dev.ide.agent.FileChange
import dev.ide.agent.TodoItem
import dev.ide.agent.Location
import dev.ide.agent.ModelImage
import dev.ide.agent.PreviewImage
import dev.ide.agent.RunResult
import dev.ide.agent.TaskRunResult
import dev.ide.agent.TextEdit
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema

/**
 * The built-in tool set, bound to an [AgentWorkspace]. Read tools never mutate; write tools set
 * [AgentTool.mutating] so the loop gates them through the permission policy. Output is formatted to be
 * compact and readable to the model.
 */
private val DEPENDENCY_SCOPES = listOf("implementation", "api", "compileOnly", "runtimeOnly", "testImplementation")

fun builtinTools(ws: AgentWorkspace): List<AgentTool> = listOf(
    tool(
        name = "read_file",
        description = "Read a file's current text, including any unsaved editor changes. Optionally restrict to a 1-based, inclusive line range.",
        parameters = toolSchema {
            string("path", "File path, absolute or workspace-relative.")
            integer("start_line", "First line to read (1-based).", required = false)
            integer("end_line", "Last line to read (1-based, inclusive).", required = false)
        },
        summary = { "read ${it.optString("path") ?: "file"}" },
    ) { args ->
        val text = ws.readFile(args.string("path"), args.optInt("start_line"), args.optInt("end_line"))
        ToolExecutionResult.ok(cappedText(text, "Re-read a narrower start_line/end_line range for the rest."))
    },

    tool(
        name = "list_dir",
        description = "List the entries of a directory.",
        parameters = toolSchema { string("path", "Directory path.") },
        summary = { "list ${it.optString("path") ?: "dir"}" },
    ) { args ->
        val entries = ws.listDir(args.string("path"))
        if (entries.isEmpty()) ToolExecutionResult.ok("(empty)")
        else ToolExecutionResult.ok(capped(entries, "entries") { (if (it.isDirectory) "[dir] " else "      ") + it.name })
    },

    tool(
        name = "search_text",
        description = "Search file contents across the project and return matching locations.",
        parameters = toolSchema {
            string("query", "Text or regular expression to find.")
            boolean("regex", "Treat the query as a regular expression.", required = false)
            boolean("case_sensitive", "Match case-sensitively.", required = false)
        },
        summary = { "search \"${it.optString("query").orEmpty()}\"" },
    ) { args ->
        val matches = ws.searchText(
            query = args.string("query"),
            regex = args.optBoolean("regex") ?: false,
            caseSensitive = args.optBoolean("case_sensitive") ?: false,
        )
        if (matches.isEmpty()) ToolExecutionResult.ok("No matches.")
        else ToolExecutionResult.ok(capped(matches, "matches") { "${it.path}:${it.line}:${it.column}: ${it.lineText.trim()}" })
    },

    tool(
        name = "find_symbol",
        description = "Find declarations (classes, methods, fields) by name or fragment.",
        parameters = toolSchema { string("query", "Symbol name or fragment.") },
        summary = { "find symbol \"${it.optString("query").orEmpty()}\"" },
    ) { args ->
        val hits = ws.findSymbol(args.string("query"))
        if (hits.isEmpty()) ToolExecutionResult.ok("No symbols found.")
        else ToolExecutionResult.ok(capped(hits, "symbols") { hit ->
            "${hit.kind} ${hit.name}" + (hit.path?.let { "  $it:${hit.line}" } ?: "")
        })
    },

    tool(
        name = "get_diagnostics",
        description = "Report compiler and analyzer diagnostics for a file over its current text. Use this to check that an edit is valid.",
        parameters = toolSchema { string("path", "File path.") },
        summary = { "diagnostics ${it.optString("path") ?: "file"}" },
    ) { args ->
        val diagnostics = ws.diagnostics(args.string("path"))
        if (diagnostics.isEmpty()) ToolExecutionResult.ok("No diagnostics.")
        else ToolExecutionResult.ok(capped(diagnostics, "diagnostics") { "${it.line}:${it.column} ${it.severity}: ${it.message}" })
    },

    tool(
        name = "project_overview",
        description = "Summarize the project: its modules, their types, source roots, and dependencies.",
        parameters = toolSchema { },
        summary = { "project overview" },
    ) { _ ->
        val overview = ws.projectOverview()
        val sb = StringBuilder("Project: ${overview.name}")
        overview.modules.forEach { m ->
            sb.append("\n\nModule ${m.name} (${m.type})")
            m.languageLevel?.let { sb.append(", language level ").append(it) }
            sb.append("\n  source roots: ").append(m.sourceRoots.joinToString(", ").ifEmpty { "(none)" })
            sb.append("\n  dependencies: ").append(m.dependencies.joinToString(", ").ifEmpty { "(none)" })
        }
        ToolExecutionResult.ok(sb.toString())
    },

    tool(
        name = "create_file",
        description = "Create a new file with the given content, creating parent directories as needed. Fails if the file already exists.",
        parameters = toolSchema {
            string("path", "Path of the new file.")
            string("content", "Full file content.")
        },
        mutating = true,
        summary = { "create ${it.optString("path") ?: "file"}" },
        preview = { args -> listOf(FileChange(args.string("path"), null, args.string("content"))) },
    ) { args -> ToolExecutionResult.ok("Created " + ws.createFile(args.string("path"), args.string("content"))) },

    tool(
        name = "write_file",
        description = "Replace a file's entire content, creating it if it does not exist. Prefer edit_file for small changes.",
        parameters = toolSchema {
            string("path", "File path.")
            string("content", "New full content.")
        },
        mutating = true,
        summary = { "write ${it.optString("path") ?: "file"}" },
        preview = { args ->
            val path = args.string("path")
            listOf(FileChange(path, runCatching { ws.readFile(path) }.getOrNull(), args.string("content")))
        },
    ) { args ->
        ws.writeFile(args.string("path"), args.string("content"))
        ToolExecutionResult.ok("Wrote ${args.string("path")}")
    },

    tool(
        name = "edit_file",
        description = "Replace an exact snippet in a file. old_string must match the file exactly and occur once, unless replace_all is set.",
        parameters = toolSchema {
            string("path", "File path.")
            string("old_string", "Exact text to replace.")
            string("new_string", "Replacement text.")
            boolean("replace_all", "Replace every occurrence instead of requiring a unique match.", required = false)
        },
        mutating = true,
        summary = { "edit ${it.optString("path") ?: "file"}" },
        preview = { args -> listOfNotNull(previewEdit(ws, args)) },
    ) { args -> editFile(ws, args) },

    tool(
        name = "create_dir",
        description = "Create a directory, including intermediate directories.",
        parameters = toolSchema { string("path", "Directory path.") },
        mutating = true,
        summary = { "create dir ${it.optString("path") ?: ""}" },
    ) { args -> ToolExecutionResult.ok("Created " + ws.createDir(args.string("path"))) },

    tool(
        name = "rename_path",
        description = "Rename a file or directory in place.",
        parameters = toolSchema {
            string("path", "Path to rename.")
            string("new_name", "New simple name (not a full path).")
        },
        mutating = true,
        summary = { "rename ${it.optString("path") ?: ""}" },
    ) { args -> ToolExecutionResult.ok("Renamed to " + ws.renamePath(args.string("path"), args.string("new_name"))) },

    tool(
        name = "move_path",
        description = "Move a file or directory into a destination directory.",
        parameters = toolSchema {
            string("path", "Path to move.")
            string("dest_dir", "Destination directory.")
        },
        mutating = true,
        summary = { "move ${it.optString("path") ?: ""}" },
    ) { args -> ToolExecutionResult.ok("Moved to " + ws.movePath(args.string("path"), args.string("dest_dir"))) },

    tool(
        name = "delete_path",
        description = "Delete a file or directory.",
        parameters = toolSchema { string("path", "Path to delete.") },
        mutating = true,
        summary = { "delete ${it.optString("path") ?: ""}" },
    ) { args ->
        val ok = ws.deletePath(args.string("path"))
        if (ok) ToolExecutionResult.ok("Deleted ${args.string("path")}")
        else ToolExecutionResult.error("Path not found: ${args.string("path")}")
    },

    tool(
        name = "add_dependency",
        description = "Add a Maven-coordinate dependency (group:name:version) to a module. A library only the tests " +
            "use (JUnit, a mocking library) belongs in testImplementation.",
        parameters = toolSchema {
            string("module", "Module name.")
            string("coordinate", "Maven coordinate, for example com.squareup.okhttp3:okhttp:4.12.0.")
            string(
                "scope", "Where it is used: implementation (default), api (also exposed to modules that depend on this one), " +
                    "compileOnly, runtimeOnly, or testImplementation (tests only).",
                required = false, enum = DEPENDENCY_SCOPES,
            )
        },
        mutating = true,
        summary = { "add ${it.optString("coordinate").orEmpty()} to ${it.optString("module").orEmpty()}" },
    ) { args ->
        val scope = args.optString("scope")?.takeIf { it.isNotBlank() } ?: "implementation"
        if (scope !in DEPENDENCY_SCOPES) {
            ToolExecutionResult.error("Unknown scope \"$scope\". Use one of: ${DEPENDENCY_SCOPES.joinToString()}.")
        } else {
            ToolExecutionResult.ok(ws.addDependency(args.string("module"), args.string("coordinate"), scope))
        }
    },

    tool(
        name = "remove_dependency",
        description = "Remove a library dependency from a module. To change a dependency's version or scope, remove it " +
            "and add it again.",
        parameters = toolSchema {
            string("module", "Module name.")
            string("coordinate", "The dependency as declared, group:name or group:name:version.")
        },
        mutating = true,
        summary = { "remove ${it.optString("coordinate").orEmpty()} from ${it.optString("module").orEmpty()}" },
    ) { args -> ToolExecutionResult.ok(ws.removeDependency(args.string("module"), args.string("coordinate"))) },

    tool(
        name = "run_program",
        description = "Compile a module and run its main() on the in-process VM, returning the program output, " +
            "exit code, and any compile errors. Optionally pipe text to standard input (consumed line by line, " +
            "then EOF). Use this to verify that a change actually builds and behaves correctly. The run is " +
            "sandboxed and time-limited.",
        parameters = toolSchema {
            string("module", "Module to run. Defaults to the project's main module.", required = false)
            string("stdin", "Text piped to the program's standard input.", required = false)
        },
        // Executes code with real side effects, so it is permission-gated like the other impactful tools.
        mutating = true,
        summary = { "run ${it.optString("module") ?: "program"}" },
    ) { args -> formatRun(ws.runProgram(args.optString("module"), args.optString("stdin").orEmpty())) },

    // --- Code intelligence (uses the engine's semantic navigation, not text matching) ---

    tool(
        name = "go_to_definition",
        description = "Resolve the symbol on a line to its declaration location(s). Give the 1-based line and the " +
            "exact identifier text on that line. Supported for Kotlin sources and Android resource references " +
            "(@type/name, R.type.name).",
        parameters = toolSchema {
            string("path", "File path.")
            integer("line", "1-based line the symbol is on.")
            string("symbol", "The identifier to resolve on that line (a method, class, or resource name).", required = false)
        },
        summary = { "go to definition of ${it.optString("symbol") ?: "symbol"}" },
    ) { args ->
        val locs = ws.goToDefinition(args.string("path"), resolveOffset(ws, args.string("path"), args.int("line"), args.optString("symbol")))
        if (locs.isEmpty()) ToolExecutionResult.ok("No definition found (Kotlin sources and Android resource references are supported).")
        else ToolExecutionResult.ok(locs.joinToString("\n") { formatLocation(it) })
    },

    tool(
        name = "find_references",
        description = "Find every reference to the symbol on a line, project-wide. Give the 1-based line and the " +
            "identifier text on that line. Java (JDT) today.",
        parameters = toolSchema {
            string("path", "File path.")
            integer("line", "1-based line the symbol is on.")
            string("symbol", "The identifier to find references to.", required = false)
        },
        summary = { "find references to ${it.optString("symbol") ?: "symbol"}" },
    ) { args ->
        val refs = ws.findReferences(args.string("path"), resolveOffset(ws, args.string("path"), args.int("line"), args.optString("symbol")))
        if (refs.isEmpty()) ToolExecutionResult.ok("No references found.")
        else ToolExecutionResult.ok("${refs.size} reference(s):\n" + capped(refs, "references") { formatLocation(it) })
    },

    tool(
        name = "project_diagnostics",
        description = "Report compiler and analyzer diagnostics across every source file in the project. Set " +
            "errors_only to skip warnings and infos. Use this to survey the health of the whole project.",
        parameters = toolSchema { boolean("errors_only", "Report only errors.", required = false) },
        summary = { "project diagnostics" },
    ) { args ->
        val diags = ws.projectDiagnostics(args.optBoolean("errors_only") ?: false)
        if (diags.isEmpty()) ToolExecutionResult.ok("No diagnostics.")
        else ToolExecutionResult.ok(
            capped(diags, "diagnostics") { "${it.path}:${it.line}:${it.column} ${it.severity}: ${it.message}" },
        )
    },

    tool(
        name = "rename_symbol",
        description = "Semantically rename the symbol on a line to a new name across the whole project, updating " +
            "every reference. Give the 1-based line, the current identifier on that line, and the new name. Java " +
            "(JDT) today. Prefer this over edit_file for renames.",
        parameters = toolSchema {
            string("path", "File path.")
            integer("line", "1-based line the symbol is on.")
            string("symbol", "The current identifier to rename.")
            string("new_name", "The new identifier.")
        },
        mutating = true,
        summary = { "rename ${it.optString("symbol").orEmpty()} to ${it.optString("new_name").orEmpty()}" },
    ) { args ->
        val r = ws.renameSymbol(
            args.string("path"),
            resolveOffset(ws, args.string("path"), args.int("line"), args.optString("symbol")),
            args.string("new_name"),
        )
        if (!r.success) ToolExecutionResult.error(r.message)
        else ToolExecutionResult.ok("${r.message} (${r.occurrences} occurrence(s) across ${r.filesChanged} file(s)).")
    },

    tool(
        name = "list_quick_fixes",
        description = "List the quick fixes and intentions available on a line (add a missing import, remove an " +
            "unused one, create a resource, and so on). Apply one with apply_quick_fix.",
        parameters = toolSchema {
            string("path", "File path.")
            integer("line", "1-based line to inspect.")
        },
        summary = { "quick fixes on ${it.optString("path") ?: "file"}:${it.optInt("line") ?: 0}" },
    ) { args ->
        val fixes = ws.quickFixes(args.string("path"), args.int("line"))
        if (fixes.isEmpty()) ToolExecutionResult.ok("No quick fixes available on that line.")
        else ToolExecutionResult.ok(fixes.joinToString("\n") { "[${it.index}] ${it.title} (${it.kind})" })
    },

    tool(
        name = "apply_quick_fix",
        description = "Apply the quick fix at the given index (from list_quick_fixes) on a line, editing the file.",
        parameters = toolSchema {
            string("path", "File path.")
            integer("line", "1-based line, matching the list_quick_fixes call.")
            integer("index", "The fix index reported by list_quick_fixes.")
        },
        mutating = true,
        summary = { "apply quick fix #${it.optInt("index") ?: 0}" },
    ) { args -> ToolExecutionResult.ok(ws.applyQuickFix(args.string("path"), args.int("line"), args.int("index"))) },

    tool(
        name = "format_file",
        description = "Reformat the whole file with the project's code style.",
        parameters = toolSchema { string("path", "File path.") },
        mutating = true,
        summary = { "format ${it.optString("path") ?: "file"}" },
    ) { args -> ToolExecutionResult.ok(ws.formatFile(args.string("path"))) },

    tool(
        name = "organize_imports",
        description = "Sort and remove unused imports in the file.",
        parameters = toolSchema { string("path", "File path.") },
        mutating = true,
        summary = { "organize imports in ${it.optString("path") ?: "file"}" },
    ) { args -> ToolExecutionResult.ok(ws.organizeImports(args.string("path"))) },

    // --- Build & dependencies ---

    tool(
        name = "list_tasks",
        description = "List the runnable build and run tasks for the project (run a Java main, assemble an APK, and " +
            "so on), each with the id to pass to run_task.",
        parameters = toolSchema { },
        summary = { "list tasks" },
    ) { _ ->
        val tasks = ws.listTasks()
        if (tasks.isEmpty()) ToolExecutionResult.ok("No tasks available.")
        else ToolExecutionResult.ok(tasks.joinToString("\n") { "${it.id}  —  ${it.label} [${it.group}]" })
    },

    tool(
        name = "run_task",
        description = "Run a build or run task by id (from list_tasks) and wait for it to finish, returning its " +
            "status, a trimmed log, and any diagnostics. Use this to build or assemble; use run_program to run a " +
            "console main and read its output.",
        parameters = toolSchema { string("id", "Task id from list_tasks.") },
        mutating = true,
        summary = { "run task ${it.optString("id").orEmpty()}" },
    ) { args -> formatTaskRun(ws.runTask(args.string("id"))) },

    tool(
        name = "search_dependency",
        description = "Search Maven Central and Google Maven for a library, returning matching coordinates " +
            "(group:name:version). Use a result with add_dependency.",
        parameters = toolSchema {
            string("query", "A name or partial coordinate, e.g. \"okhttp\" or \"androidx.compose\".")
            string("module", "Module to judge compatibility against.", required = false)
        },
        summary = { "search dependency \"${it.optString("query").orEmpty()}\"" },
    ) { args ->
        val hits = ws.searchDependency(args.string("query"), args.optString("module"))
        if (hits.isEmpty()) ToolExecutionResult.ok("No matching libraries found.")
        else ToolExecutionResult.ok(hits.joinToString("\n") { h ->
            "${h.coordinate} (${h.packaging})" + if (!h.compatible) "  [incompatible: ${h.note ?: "?"}]" else ""
        })
    },

    // --- Memory (persists across sessions) ---

    tool(
        name = "read_memory",
        description = "Read the agent's project memory: the project's own instruction files plus notes you have " +
            "saved for this project across sessions. Read this early to recall conventions and prior decisions.",
        parameters = toolSchema { },
        summary = { "read memory" },
    ) { _ -> ToolExecutionResult.ok(ws.readMemory().ifBlank { "(no memory saved yet)" }) },

    tool(
        name = "write_memory",
        description = "Save durable notes about this project for future sessions (conventions, architecture, " +
            "decisions). This replaces your saved notes, so include everything worth keeping. The project's own " +
            "instruction files are not affected.",
        parameters = toolSchema { string("content", "The full note text to persist (Markdown).") },
        summary = { "update project memory" },
    ) { args -> ToolExecutionResult.ok(ws.writeMemory(args.string("content"))) },

    // --- Web ---

    tool(
        name = "web_fetch",
        description = "Fetch a web page or raw file over HTTP(S) and return its readable text content (truncated). " +
            "Use it to read documentation, a changelog, or a URL referenced in the code or by the user.",
        parameters = toolSchema {
            string("url", "The absolute http(s) URL to fetch.")
            integer("max_chars", "Maximum characters to return (default 20000).", required = false)
        },
        summary = { "fetch ${it.optString("url").orEmpty()}" },
    ) { args ->
        val url = args.string("url")
        ToolExecutionResult.ok(untrusted(url, ws.fetchUrl(url, args.optInt("max_chars") ?: 20_000)))
    },

    tool(
        name = "http_request",
        description = "Make an arbitrary HTTP(S) request, like curl: choose the method, headers, and body. " +
            "Returns the status line, key response headers, and the response body (truncated). Use web_fetch " +
            "for a simple GET of a page; use this when you need POST/PUT/PATCH/DELETE, custom headers, or a " +
            "request body (e.g. calling a REST API).",
        parameters = toolSchema {
            string("url", "The absolute http(s) URL.")
            string("method", "HTTP method.", required = false, enum = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"))
            stringArray("headers", "Request headers, each as \"Name: value\".", required = false)
            string("body", "Request body, for POST/PUT/PATCH.", required = false)
            integer("max_chars", "Maximum response characters to return (default 20000).", required = false)
        },
        // Outward-facing: a POST/PUT/DELETE can change remote state, so the user approves each request.
        mutating = true,
        summary = { "${it.optString("method")?.ifBlank { null } ?: "GET"} ${it.optString("url").orEmpty()}" },
    ) { args ->
        val url = args.string("url")
        ToolExecutionResult.ok(
            untrusted(
                url,
                ws.httpRequest(
                    method = args.optString("method")?.ifBlank { null } ?: "GET",
                    url = url,
                    headers = args.stringList("headers"),
                    body = args.optString("body"),
                    maxChars = args.optInt("max_chars") ?: 20_000,
                ),
            ),
        )
    },

    tool(
        name = "todo_write",
        description = "Record your plan for a multi-step task as a checklist the user can follow. Send the WHOLE " +
            "list every time (it replaces the previous one), with exactly one item in_progress while you work and " +
            "items marked completed as soon as they are done. Use it for tasks of three or more steps; skip it " +
            "for a quick question or a one-line fix.",
        parameters = TODO_SCHEMA,
        summary = { "update plan" },
    ) { args -> todoWrite(args) },

    tool(
        name = "screenshot_preview",
        description = "Render a Compose @Preview or an XML layout and look at it, to see what the UI actually looks " +
            "like after a change (layout, spacing, colours, text). Give the file's path: its preview is rendered " +
            "even when the user does not have it open. For a Kotlin file with several @Preview functions, name " +
            "the one to render in `preview` (default: the first). With no path, captures the preview the user " +
            "has on screen.",
        parameters = toolSchema {
            string("path", "Kotlin file with a @Preview, or a layout XML. Omit to capture the preview on screen.", required = false)
            string("preview", "Name of the @Preview function to render; omit for the file's first.", required = false)
        },
        summary = { "screenshot preview" + (it.optString("path")?.let { p -> " of ${p.substringAfterLast('/')}" } ?: "") },
    ) { args ->
        val path = args.optString("path")?.ifBlank { null }
        val preview = args.optString("preview")?.ifBlank { null }
        // The pane on screen answers first: it is cheap and it is what the user sees. Not when a particular
        // preview is asked for, since the pane may be showing another of the file's previews.
        val onScreen = if (preview == null) ws.previewScreenshot(path) else null
        if (onScreen != null) return@tool previewResult(ws, onScreen, emptyList())
        if (path == null) {
            return@tool ToolExecutionResult.error(
                "No preview is showing. Pass `path` (a Kotlin file with a @Preview, or a layout XML) to render one.",
            )
        }
        val rendered = ws.renderPreview(path, preview)
            ?: return@tool ToolExecutionResult.error(
                "No preview is showing for $path, and this IDE cannot render previews off screen. Ask the user to " +
                    "open the preview pane for the file, then try again.",
            )
        previewResult(ws, rendered.image, rendered.problems)
    },

    tool(
        name = "view_image",
        description = "Look at an image file in the project (PNG, JPEG, WebP or GIF), such as a screenshot, an " +
            "icon or a drawable, to check what it shows. Vector drawables are XML: read those with read_file.",
        parameters = toolSchema { string("path", "Image file path.") },
        summary = { "view ${it.optString("path") ?: "image"}" },
    ) { args -> viewImage(ws, args.string("path")) },
)

/** `todo_write` takes an array of objects, which [toolSchema] cannot express, so its schema is spelled out. */
private val TODO_SCHEMA = """
    {"type":"object","properties":{"todos":{"type":"array","description":"The full plan, in order.",
    "items":{"type":"object","properties":{
    "content":{"type":"string","description":"The step, as a short imperative sentence."},
    "status":{"type":"string","enum":["pending","in_progress","completed"]}},
    "required":["content","status"],"additionalProperties":false}}},
    "required":["todos"],"additionalProperties":false}
""".trimIndent().replace("\n", "")

private fun todoWrite(args: ToolArgs): ToolExecutionResult {
    val items = AgentJson.parseToJsonElement(args.raw()).asObj()?.get("todos").asArr()
        ?.mapNotNull { it.asObj() }
        ?.mapNotNull { o ->
            val content = o["content"].asStr()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TodoItem(content, o["status"].asStr() ?: "pending")
        }
        ?: return ToolExecutionResult.error("todos must be an array of {content, status} objects.")
    val done = items.count { it.status == "completed" }
    return ToolExecutionResult(
        "Plan updated: $done of ${items.size} steps completed.",
        event = AgentEvent.TodosUpdated(items),
    )
}

private suspend fun viewImage(ws: AgentWorkspace, path: String): ToolExecutionResult {
    val type = imageMediaType(path)
        ?: return ToolExecutionResult.error("$path is not a PNG, JPEG, WebP or GIF image.")
    val bytes = ws.readBytes(path)
    val prepared = prepareForModel(ws, bytes, type)
    if (prepared != null) {
        val size = if (prepared.scaled) {
            "${prepared.sourceWidth}x${prepared.sourceHeight}, shown at ${prepared.width}x${prepared.height}"
        } else {
            "${prepared.width}x${prepared.height}"
        }
        return ToolExecutionResult("Image $path ($size, ${bytes.size / 1024} KB).", images = listOf(prepared.toPart()))
    }
    if (bytes.size > MAX_IMAGE_BYTES) {
        return ToolExecutionResult.error("$path is ${bytes.size / 1024} KB, over the ${MAX_IMAGE_BYTES / 1024} KB an image may be.")
    }
    val data = java.util.Base64.getEncoder().encodeToString(bytes)
    return ToolExecutionResult("Image $path (${bytes.size / 1024} KB).", images = listOf(ContentPart.Image(type, data)))
}

/** The media type for an image path every provider accepts, or null for anything else. */
fun imageMediaType(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> null
}

/** Providers cap an image at about 5 MB; base64 adds a third, so the raw file stays under this. */
private const val MAX_IMAGE_BYTES = 3_700_000

/** What [editFile] would produce, or null when it would fail (the call itself then reports why). */
private suspend fun previewEdit(ws: AgentWorkspace, args: ToolArgs): FileChange? {
    val path = args.string("path")
    val old = args.string("old_string")
    if (old.isEmpty()) return null
    val text = runCatching { ws.readFile(path) }.getOrNull() ?: return null
    val count = countOccurrences(text, old)
    val replaceAll = args.optBoolean("replace_all") ?: false
    if (count == 0 || (count > 1 && !replaceAll)) return null
    var after = text
    buildReplaceEdits(text, old, args.string("new_string"), replaceAll).sortedByDescending { it.offset }.forEach { e ->
        after = after.substring(0, e.offset) + e.newText + after.substring(e.offset + e.oldLength)
    }
    return FileChange(path, text, after)
}

/**
 * Converts a 1-based [line] (plus the optional [symbol] on it) to a character offset in the file's current
 * text. The symbol places the caret precisely on the identifier; without it the caret lands at the line
 * start. Out-of-range lines clamp to the end of the file.
 */
/**
 * Fences content fetched from the network, which is the one tool channel an outsider can write directly. The
 * marker pairs with the grounding rule that tool output is data: it gives the model an unambiguous boundary
 * around text that a page author, not the user, controls. It is a mitigation and not a guarantee — the
 * permission gate on mutating tools is what actually contains a successful injection.
 */
private fun untrusted(source: String, body: String): String =
    "<untrusted-content source=\"$source\">\n$body\n</untrusted-content>"

/**
 * Renders at most [MAX_RESULT_ROWS] rows and says plainly how many were dropped.
 *
 * Bounding a listing here, rather than trimming the transcript later, is what keeps the conversation both small
 * and cacheable: a result that arrives bounded is sent once, cached, and re-read at a fraction of the input
 * rate for the rest of the task, whereas rewriting an oversized one after the fact changes the prompt bytes
 * that every later turn sits behind and drops them all out of cache. The dropped count is reported so the model
 * narrows its query instead of assuming it has seen everything.
 */
private fun <T> capped(items: List<T>, noun: String, render: (T) -> String): String {
    val shown = items.take(MAX_RESULT_ROWS).joinToString("\n", transform = render)
    val dropped = items.size - MAX_RESULT_ROWS
    if (dropped <= 0) return shown
    return "$shown\n… and $dropped more $noun not shown. Narrow the query to see them."
}

/**
 * The same bound, but keeping the END of the text. For a run or build log the interesting part — the failure,
 * the stack trace, the exit — is at the bottom, so truncating the head is what preserves the answer.
 */
private fun cappedTail(text: String, hint: String): String {
    if (text.length <= MAX_RESULT_CHARS) return text
    val dropped = text.length - MAX_RESULT_CHARS
    return "… $dropped earlier characters not shown. $hint\n" + text.takeLast(MAX_RESULT_CHARS)
}

/** The same bound for a single blob of text, such as a whole-file read. */
private fun cappedText(text: String, hint: String): String {
    if (text.length <= MAX_RESULT_CHARS) return text
    val dropped = text.length - MAX_RESULT_CHARS
    return text.take(MAX_RESULT_CHARS) + "\n… and $dropped more characters not shown. $hint"
}

/** Rows a listing tool returns before it starts reporting a remainder instead. */
private const val MAX_RESULT_ROWS = 200

/** Characters a single-blob tool result returns before it starts reporting a remainder instead. */
private const val MAX_RESULT_CHARS = 60_000

private suspend fun resolveOffset(ws: AgentWorkspace, path: String, line: Int, symbol: String?): Int {
    val text = ws.readFile(path)
    var offset = 0
    var current = 1
    while (current < line && offset < text.length) {
        val nl = text.indexOf('\n', offset)
        if (nl < 0) return text.length
        offset = nl + 1
        current++
    }
    if (symbol.isNullOrEmpty()) return offset
    val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
    val inLine = text.indexOf(symbol, offset)
    return if (inLine in offset until lineEnd) inLine else offset
}

private fun formatLocation(loc: Location): String {
    val where = if (loc.line > 0) "${loc.path}:${loc.line}:${loc.column}" else loc.path
    return if (loc.label.isNotBlank()) "$where  ${loc.label}" else where
}

private fun formatTaskRun(r: TaskRunResult): ToolExecutionResult {
    val sb = StringBuilder()
    sb.append(if (r.success) "Task succeeded" else "Task ${r.status}").append('.')
    // A build log is the largest thing any tool returns — a failing build can produce thousands of lines — so
    // it is bounded here rather than left to be trimmed out of the transcript later.
    if (r.diagnostics.isNotEmpty()) {
        sb.append("\n\n--- diagnostics ---\n").append(capped(r.diagnostics, "diagnostics") { it })
    }
    if (r.log.isNotBlank()) {
        sb.append("\n\n--- log ---\n").append(cappedTail(r.log.trimEnd(), "Re-run the task to see the whole log."))
    }
    return ToolExecutionResult(sb.toString(), isError = !r.success)
}

private fun formatRun(r: RunResult): ToolExecutionResult {
    if (!r.compiled) {
        val detail = if (r.diagnostics.isEmpty()) "" else "\n" + capped(r.diagnostics, "diagnostics") { it }
        return ToolExecutionResult.error("Compilation failed; the program did not start.$detail")
    }
    val sb = StringBuilder()
    sb.append(
        if (r.finished) "Program finished with exit code ${r.exitCode ?: "unknown"}."
        else "Program did not finish (it timed out or is still waiting).",
    )
    // Program output is unbounded by nature — a chatty loop can print megabytes — and the tail is the part
    // that explains how the run ended, so that is the end that is kept.
    if (r.output.isNotBlank()) {
        sb.append("\n\n--- output ---\n")
            .append(cappedTail(r.output.trimEnd(), "Have the program print less, or narrow what it runs."))
    }
    if (r.diagnostics.isNotEmpty()) sb.append("\n\n--- notes ---\n").append(capped(r.diagnostics, "notes") { it })
    val failed = !r.finished || (r.exitCode != null && r.exitCode != 0)
    return ToolExecutionResult(sb.toString(), isError = failed)
}

private suspend fun editFile(ws: AgentWorkspace, args: ToolArgs): ToolExecutionResult {
    val path = args.string("path")
    val old = args.string("old_string")
    val new = args.string("new_string")
    val replaceAll = args.optBoolean("replace_all") ?: false
    if (old.isEmpty()) return ToolExecutionResult.error("old_string must not be empty.")
    val text = ws.readFile(path)
    val count = countOccurrences(text, old)
    if (count == 0) return ToolExecutionResult.error("old_string was not found in $path.")
    if (count > 1 && !replaceAll) {
        return ToolExecutionResult.error(
            "old_string occurs $count times in $path. Add surrounding context to make it unique, or set replace_all.",
        )
    }
    ws.applyEdits(path, buildReplaceEdits(text, old, new, replaceAll))
    return ToolExecutionResult.ok("Edited $path ($count replacement${if (count == 1) "" else "s"}).")
}

private fun countOccurrences(text: String, sub: String): Int {
    var index = text.indexOf(sub)
    var count = 0
    while (index >= 0) {
        count++
        index = text.indexOf(sub, index + sub.length)
    }
    return count
}

private fun buildReplaceEdits(text: String, old: String, new: String, all: Boolean): List<TextEdit> {
    val edits = ArrayList<TextEdit>()
    var index = text.indexOf(old)
    while (index >= 0) {
        edits += TextEdit(index, old.length, new)
        if (!all) break
        index = text.indexOf(old, index + old.length)
    }
    return edits
}

/** A preview frame for the model, with whatever went wrong in rendering it listed under the caption. */
private suspend fun previewResult(ws: AgentWorkspace, shot: PreviewImage, problems: List<String>): ToolExecutionResult {
    val prepared = prepareForModel(ws, shot.png, "image/png")
    val shown = prepared?.takeIf { it.scaled }?.let { ", shown at ${it.width}x${it.height}" }.orEmpty()
    val caption = "Preview of ${shot.label} in ${shot.path} (${shot.width}x${shot.height}$shown)." +
        problems.joinToString("") { "\n- $it" }
    val image = prepared?.toPart() ?: ContentPart.Image("image/png", java.util.Base64.getEncoder().encodeToString(shot.png))
    return ToolExecutionResult(caption, images = listOf(image))
}

/** [bytes] scaled for the model by the host, or null when the host cannot (the bytes are then sent as they are). */
private suspend fun prepareForModel(ws: AgentWorkspace, bytes: ByteArray, mediaType: String): ModelImage? = try {
    ws.prepareImage(bytes, mediaType)
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

private fun ModelImage.toPart(): ContentPart.Image =
    ContentPart.Image(mediaType, java.util.Base64.getEncoder().encodeToString(data))

private fun tool(
    name: String,
    description: String,
    parameters: String,
    mutating: Boolean = false,
    summary: (ToolArgs) -> String = { name },
    preview: (suspend (ToolArgs) -> List<FileChange>)? = null,
    action: suspend (ToolArgs) -> ToolExecutionResult,
): AgentTool = object : AgentTool {
    override val spec: ToolSpec = ToolSpec(name, description, parameters)
    override val mutating: Boolean = mutating
    override fun summarize(args: ToolArgs): String = summary(args)
    override suspend fun preview(args: ToolArgs): List<FileChange> =
        preview?.let { runCatching { it(args) }.getOrNull() }.orEmpty()
    override suspend fun execute(args: ToolArgs): ToolExecutionResult = action(args)
}
