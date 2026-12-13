package dev.ide.preview.impl

/**
 * Thrown when a custom view (or the runtime that hosts it) can't be previewed, carrying a human-readable
 * reason. The inflater catches it and records the message as a [dev.ide.preview.PreviewProblem] so the
 * failure is visible in the preview pane instead of silently degrading to a generic placeholder — without
 * a message the user has no way to tell whether a constructor threw or this rendering cannot run the view
 * at all.
 */
class CustomViewPreviewException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
