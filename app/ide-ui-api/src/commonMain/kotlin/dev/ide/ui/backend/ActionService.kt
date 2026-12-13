package dev.ide.ui.backend

/** The IntelliJ-style action surface: resolve/invoke contributed toolbar/menu/palette actions. */
interface ActionService {
    /** The visible actions for [ctx]'s place, ordered for display. */
    fun actionsFor(ctx: UiActionContext): List<UiActionItem> = emptyList()

    /** The resolved menu tree for [ctx]'s place (a context menu). */
    fun menuFor(ctx: UiActionContext): UiMenuGroup = UiMenuGroup()

    /** Run the action [id] and return its outcome (a message + effects to apply). */
    suspend fun invokeAction(id: String, ctx: UiActionContext): UiActionResult = UiActionResult()
}
