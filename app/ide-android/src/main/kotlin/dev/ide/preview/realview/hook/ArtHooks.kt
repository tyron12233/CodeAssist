package dev.ide.preview.realview.hook

import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method

/**
 * ART method hooking for the preview process: LSPlant, with Dobby as its inline hooker and xDL resolving libart's
 * symbols, all inside the prebuilt `libpreviewhook.so` (source and build script in `app/ide-android/native/previewhook`).
 *
 * A hook replaces a framework method's implementation in THIS process only. It is meant for `:preview`, where a
 * crash costs a render, never the editor. Everything here degrades to "not available" ([failure] says why): callers
 * keep their unhooked path.
 */
object ArtHooks {

    private const val TAG = "PreviewHook"

    @Volatile private var initialized: Boolean? = null

    /** Why hooking is unavailable, once [available] returned false. */
    @Volatile var failure: String? = null
        private set

    /** Loads the library and initialises LSPlant, once per process. */
    fun available(): Boolean {
        initialized?.let { return it }
        synchronized(this) {
            initialized?.let { return it }
            val ok = runCatching { init() }.getOrElse { t ->
                failure = "${t.javaClass.simpleName}: ${t.message}"
                false
            }
            if (!ok) Log.w(TAG, "ART hooks unavailable: $failure")
            initialized = ok
            return ok
        }
    }

    private fun init(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Hidden members (ResourcesImpl.ThemeImpl, TypedArray's arrays, XmlBlock) are reached by reflection.
            if (!HiddenApiBypass.addHiddenApiExemptions("L")) {
                failure = "hidden API exemption refused"
                return false
            }
        }
        try {
            System.loadLibrary("previewhook")
        } catch (e: UnsatisfiedLinkError) {
            failure = "libpreviewhook.so not loadable on ${Build.SUPPORTED_ABIS.firstOrNull()}: ${e.message}"
            return false
        }
        if (!nativeInit()) {
            failure = "LSPlant could not initialise on API ${Build.VERSION.SDK_INT}"
            return false
        }
        return true
    }

    /**
     * What a hook runs instead of the target. [args] are the target's arguments; [self] is the receiver (null for a
     * static target). [original] calls the unhooked implementation with the arguments given.
     */
    fun interface Body {
        fun invoke(self: Any?, args: Array<Any?>, original: Original): Any?
    }

    fun interface Original {
        fun call(vararg args: Any?): Any?
    }

    /** One installed hook. LSPlant calls [callback] (by reflection, hence kept by name) for every call of [target]. */
    class Hook internal constructor(val target: Member, private val static: Boolean, private val body: Body) {
        internal lateinit var backup: Method

        @Volatile var hits: Long = 0
            private set

        /** Invoked by LSPlant: `args[0]` is the receiver for an instance method, followed by the arguments. */
        fun callback(args: Array<Any?>): Any? {
            hits++
            val self = if (static) null else args[0]
            val rest = if (static) args else args.copyOfRange(1, args.size)
            return body.invoke(self, rest) { a -> callOriginal(self, a) }
        }

        private fun callOriginal(self: Any?, args: Array<out Any?>): Any? =
            try {
                backup.invoke(self, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

        fun unhook(): Boolean = nativeUnhook(target)
    }

    /** Hooks [target] (a method or constructor), or returns null when hooking is unavailable or LSPlant refused it. */
    fun hook(target: Member, body: Body): Hook? {
        if (!available()) return null
        val hook = Hook(target, java.lang.reflect.Modifier.isStatic(target.modifiers), body)
        val callback = Hook::class.java.getDeclaredMethod("callback", Array<Any?>::class.java)
        val backup = nativeHook(target, hook, callback) ?: run {
            Log.w(TAG, "LSPlant refused to hook $target")
            return null
        }
        backup.isAccessible = true
        hook.backup = backup
        return hook
    }

    /**
     * Makes [method] run without inlined callees, so a hooked method that ART compiled INTO it is still reached.
     * False when that failed (or hooking is unavailable).
     */
    fun deoptimize(method: Member): Boolean = available() && nativeDeoptimize(method)

    @JvmStatic private external fun nativeInit(): Boolean
    @JvmStatic private external fun nativeHook(target: Member, hooker: Any, callback: Method): Method?
    @JvmStatic private external fun nativeUnhook(target: Member): Boolean
    @JvmStatic private external fun nativeIsHooked(target: Member): Boolean
    @JvmStatic private external fun nativeDeoptimize(method: Member): Boolean
}
