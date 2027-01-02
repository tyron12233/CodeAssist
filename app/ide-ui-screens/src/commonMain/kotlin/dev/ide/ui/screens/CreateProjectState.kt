package dev.ide.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiProjectTemplate
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiTemplateParam
import dev.ide.ui.backend.UiTemplateSection
import dev.ide.ui.backend.ProjectService
import dev.ide.ui.backend.localized
import dev.ide.ui.LocalBackendText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One group of the configure form: its heading and the parameters in it, in the order they are shown. */
internal data class FormCard(
    val title: String?,
    val description: String?,
    val parameters: List<UiTemplateParam>,
    val scale: Boolean = false,
    val withProject: Boolean = false,
)

/**
 * One step of the configure flow. The first names the project ([project]) and also holds the [cards] that
 * belong with the name; every other step is one of the template's sections, under its [title].
 */
internal data class FormStep(
    val title: String?,
    val description: String?,
    val cards: List<FormCard>,
    val project: Boolean = false,
)

/**
 * [template]'s [parameters] as the cards its sections ask for. A section naming no parameter the template
 * has is dropped; parameters no section names share a last, untitled card (which the form titles "Options"),
 * so a template that declares no sections still gets a form.
 */
internal fun formCards(sections: List<UiTemplateSection>, parameters: List<UiTemplateParam>): List<FormCard> {
    val byKey = parameters.associateBy { it.key }
    val placed = HashSet<String>()
    val cards = sections.mapNotNull { section ->
        val held = section.keys.mapNotNull { key -> byKey[key]?.takeIf { placed.add(key) } }
        if (held.isEmpty()) null else FormCard(section.title, section.description, held, section.scale, section.withProject)
    }
    val rest = parameters.filter { it.key !in placed }
    return if (rest.isEmpty()) cards else cards + FormCard(null, null, rest)
}

/**
 * The steps that configure a project from a template: the one that names it, then one for each section. A
 * section that asks to be with the project, and the parameters no section names, stay on the first step, so
 * a template that declares no sections is one page, as it was written to be.
 */
internal fun formSteps(sections: List<UiTemplateSection>, parameters: List<UiTemplateParam>): List<FormStep> {
    val (first, own) = formCards(sections, parameters).partition { it.withProject || it.title == null }
    return listOf(FormStep(null, null, first, project = true)) + own.map { FormStep(it.title, it.description, listOf(it)) }
}

/**
 * The Create-Project form for one template: the name and package, the template's own parameters, and the
 * create itself. The package auto-derives from the name until the user edits it.
 *
 * The parameters start as the template gave them and are read again once ([ProjectService.templateParameters]):
 * what comes back can hold options that need a download first, an Android platform that is not installed
 * being the one there is. Picking one is allowed. The create then starts the download, after the package's
 * license if the user has not accepted it yet, and goes on to make the project without waiting for it.
 */
@Stable
internal class CreateProjectFormState(
    private val backend: IdeBackend,
    private val template: UiProjectTemplate,
    private val scope: CoroutineScope,
    /** Puts backend-written parameter text in the user's language, as the template's own already is. */
    private val localize: (List<UiTemplateParam>) -> List<UiTemplateParam> = { it },
) {
    var name: String by mutableStateOf(defaultName(template))
        private set
    var busy: Boolean by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set

    private var typedPackage by mutableStateOf("")
    private var packageEdited by mutableStateOf(false)

    /** The template's parameters, with the options a lookup added once it has answered. */
    var parameters: List<UiTemplateParam> by mutableStateOf(template.parameters)
        private set

    /** One value per template parameter, seeded from the template's defaults. */
    val paramValues = mutableStateMapOf<String, String>().apply {
        template.parameters.forEach { p -> put(p.key, defaultValue(p)) }
    }

    /** The flow's steps, the one that names the project first. */
    val steps: List<FormStep> get() = formSteps(template.sections, parameters)

    /** The step on screen. */
    var step: Int by mutableStateOf(0)
        private set

    val isLastStep: Boolean get() = step >= steps.lastIndex

    /** Move on to the next step; a name or package that is not valid yet keeps the flow on the step that asks for it. */
    fun next() {
        if (canCreate && !isLastStep) step++
    }

    /** Back one step. False on the first, where back leaves the form. */
    fun back(): Boolean {
        if (step == 0 || busy) return step != 0
        step--
        return true
    }

    /** The license a picked option's download is waiting on, or null. */
    var licensePrompt: LicensePrompt? by mutableStateOf(null)
        private set

    /** The parameters the user set themselves, which a later lookup must not move. */
    private val touched = HashSet<String>()

    init {
        scope.launch {
            val fresh = runCatching { backend.projects.templateParameters(template.id) }.getOrNull() ?: return@launch
            parameters = localize(fresh)
            // The lookup can know a better default (a newer platform that is installed). It is taken for a
            // parameter still on the default the form opened with, and never over a choice the user made.
            fresh.forEach { p -> if (p.key !in touched) paramValues[p.key] = defaultValue(p) }
        }
    }

    /** What the package field shows: the user's own text once they edit it, otherwise derived from the name. */
    val packageName: String
        get() = if (packageEdited) typedPackage else "com.example.${slug(name).replace("-", "")}".ifEmpty { "com.example.app" }

    val nameValid: Boolean get() = name.isNotBlank()
    val packageValid: Boolean
        get() = !template.usesPackageName || packageName.isNotBlank() && packageName.all { it.isLetterOrDigit() || it == '.' || it == '_' }
    val canCreate: Boolean get() = nameValid && packageValid && !busy

    /** The option [param] is set to. */
    fun selected(param: UiTemplateParam.Choice): UiTemplateParam.Choice.Option? =
        param.options.firstOrNull { it.value == paramValues[param.key] } ?: param.options.getOrNull(param.defaultIndex)

    /** The packages the picked options need and the device does not have, each once. */
    val downloads: List<UiSdkPackage>
        get() = parameters.filterIsInstance<UiTemplateParam.Choice>().mapNotNull { selected(it)?.download }.distinctBy { it.path }

    fun updateName(value: String) { name = value }

    fun updatePackage(value: String) {
        typedPackage = value
        packageEdited = true
    }

    fun updateParam(key: String, value: String) {
        touched += key
        paramValues[key] = value
    }

    /**
     * Create the project from the template; [onCreated] moves on to the editor when it lands. A picked
     * option's download starts first, and a license nobody accepted yet is asked about before that.
     */
    fun create(onCreated: () -> Unit) {
        if (!canCreate) return
        val unlicensed = downloads.firstOrNull { it.license != null && !it.licenseAccepted }
        if (unlicensed != null) {
            val license = unlicensed.license!!
            scope.launch {
                licensePrompt = LicensePrompt(unlicensed, license, runCatching { backend.sdk.sdkLicenseText(license) }.getOrNull())
            }
            return
        }
        createNow(onCreated)
    }

    /** Accept the prompted license and carry on with the create that was waiting on it. */
    fun acceptLicense(onCreated: () -> Unit) {
        val prompt = licensePrompt ?: return
        licensePrompt = null
        busy = true
        scope.launch {
            runCatching { backend.sdk.acceptSdkLicense(prompt.license) }
            // One license covers every package under it, so the options are marked rather than read again.
            parameters = parameters.map { p ->
                if (p !is UiTemplateParam.Choice) p
                else p.copy(options = p.options.map { o ->
                    if (o.download?.license == prompt.license) o.copy(download = o.download?.copy(licenseAccepted = true)) else o
                })
            }
            busy = false
            create(onCreated)
        }
    }

    /** Back to the form with nothing started: the user can pick a level that needs no download. */
    fun declineLicense() {
        licensePrompt = null
    }

    private fun createNow(onCreated: () -> Unit) {
        busy = true
        error = null
        val args = HashMap<String, String>().apply {
            put("name", name.trim())
            put("packageName", packageName.trim().trim('.'))
            paramValues.forEach { (key, value) -> put(key, value) }
        }
        val needed = downloads
        scope.launch {
            // Started before the project exists so the two overlap. A download that cannot start (or fails
            // later) does not stop the project: it builds against the platform the IDE has until the one it
            // asks for arrives, and Module Settings says so with a way to try again.
            needed.forEach { pkg -> runCatching { backend.sdk.installSdkPackage(pkg.path) } }
            val result = backend.projects.createProject(template.id, args)
            busy = false
            if (result.success) onCreated() else error = result.message
        }
    }
}

@Composable
internal fun rememberCreateProjectFormState(
    backend: IdeBackend,
    template: UiProjectTemplate,
    scope: CoroutineScope = rememberCoroutineScope(),
): CreateProjectFormState {
    val text = LocalBackendText.current
    return remember(backend, template, scope, text) {
        CreateProjectFormState(backend, template, scope) { fresh -> template.copy(parameters = fresh).localized(text).parameters }
    }
}
