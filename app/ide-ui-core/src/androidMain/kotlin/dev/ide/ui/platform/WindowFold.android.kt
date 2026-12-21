package dev.ide.ui.platform

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Composable
actual fun rememberWindowFold(): WindowFold? {
    val context = LocalContext.current
    val folds = remember(context) {
        val activity = context.findActivity() ?: return@remember emptyFlow()
        flow {
            val tracker = sharedTracker ?: withContext(Dispatchers.Default) { trackerFor(activity.applicationContext) }
            emitAll(tracker.windowLayoutInfo(activity))
        }.map { info ->
            info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()?.let { fold ->
                WindowFold(
                    left = fold.bounds.left,
                    top = fold.bounds.top,
                    right = fold.bounds.right,
                    bottom = fold.bounds.bottom,
                    vertical = fold.orientation == FoldingFeature.Orientation.VERTICAL,
                    halfOpened = fold.state == FoldingFeature.State.HALF_OPENED,
                    separating = fold.isSeparating,
                )
            }
        }
    }
    val fold by folds.collectAsState(initial = null)
    return fold
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * The process's one tracker. `WindowInfoTracker.getOrCreate` is not a cached lookup: every call builds a new
 * `WindowSdkExtensions`, which probes for the device's window extensions by class name, and on a phone without
 * them that probe is a failing class lookup through every dex file of a very large APK. [rememberWindowFold]
 * runs in every centered dialog, so calling it there held the main thread long enough for an ANR (3.58.1).
 * One tracker serves every activity: the activity is passed per query, to `windowLayoutInfo`.
 */
@Volatile private var sharedTracker: WindowInfoTracker? = null

private fun trackerFor(appContext: Context): WindowInfoTracker =
    sharedTracker ?: synchronized(WindowFoldTrackerLock) {
        sharedTracker ?: WindowInfoTracker.getOrCreate(appContext).also { sharedTracker = it }
    }

private object WindowFoldTrackerLock

/**
 * Create the window-layout tracker now, off the main thread, so the first dialog finds it ready. Safe to call
 * from any thread, more than once.
 */
fun warmWindowFold(context: Context) {
    runCatching { trackerFor(context.applicationContext) }
}
