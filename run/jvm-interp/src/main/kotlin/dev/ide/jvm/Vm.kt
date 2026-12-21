package dev.ide.jvm

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Stands for "no such class" in [Vm.realClassOrNull]'s memory, which cannot hold a null. */
private val NO_CLASS = Any()

/** The name prefix of a generated peer's trampoline to the real implementation its interpreted class overrides. */
private const val SUPER_PREFIX = "super$"

/** Supplies a class's bytecode by internal name (`dev/ide/jvm/Foo`), or null when no such class is available. */
fun interface ClassBytesSource {
    fun bytesFor(internalName: String): ByteArray?

    companion object {
        /** Reads class files as resources from [loader] (by default, the caller's own classpath). */
        fun fromClasspath(loader: ClassLoader = ClassBytesSource::class.java.classLoader): ClassBytesSource =
            ClassBytesSource { name ->
                loader.getResourceAsStream("$name.class")?.use { it.readBytes() }
            }
    }
}

/**
 * The resources on the PROGRAM's classpath, by the `/`-separated name a class loader takes (`assets/test.txt`),
 * in classpath order; empty when it has none by that name.
 *
 * An interpreted class is not defined by a loader that has ever seen the program's classpath: its `Class` is a
 * stand-in defined in the host, so `getResource` on it (or on its loader, or the thread's context loader)
 * searched the IDE's own classpath and answered null for every file the project ships.
 */
fun interface ProgramResources {
    fun find(name: String): List<java.net.URL>
}

/** Decides which classes the interpreter runs; the rest are handled by the [NativeBridge]. */
fun interface InterpretPolicy {
    fun interpret(internalName: String): Boolean

    companion object {
        /** Interprets every class except the platform and standard-library namespaces, which are bridged. */
        val DEFAULT = InterpretPolicy { name ->
            BRIDGED_PREFIXES.none { name.startsWith(it) }
        }
        private val BRIDGED_PREFIXES = listOf(
            "java/", "javax/", "jdk/", "sun/", "com/sun/", "kotlin/", "kotlinx/",
            "android/", "androidx/", "com/android/", "dalvik/", "org/jetbrains/",
        )

        /**
         * [base], except that a class in a bridged LIBRARY namespace that [host] cannot load is interpreted from
         * the classpath instead of being bridged to a class that isn't there.
         *
         * Bridging `kotlinx/`, `androidx/` and the rest assumes the IDE ships each class under its own name, and
         * it doesn't always: a library it doesn't bundle at all (kotlinx-datetime), and, on the R8-minified
         * Android build, one it bundles under another name. kotlinx-collections-immutable comes in with the
         * Kotlin compiler and R8 renames every class of it (`ExtensionsKt` -> `nm6` in 3.44.0), so a console
         * program calling `persistentListOf()` died in the bridge. Interpreting the project's own copy works for
         * both. A class the host does load still bridges, so the IDE's types keep their identity, and the
         * platform namespaces never fall back: java.* and android.* are not the classpath's to supply.
         *
         * The VM asks a policy once per class name, so the probe is one `Class.forName` per library class.
         */
        fun withHostFallback(host: ClassLoader, base: InterpretPolicy = DEFAULT): InterpretPolicy =
            InterpretPolicy { name ->
                base.interpret(name) || (LIBRARY_PREFIXES.any { name.startsWith(it) } && !hostLoads(host, name))
            }

        private val LIBRARY_PREFIXES = listOf("kotlin/", "kotlinx/", "androidx/", "com/android/", "org/jetbrains/")

        private fun hostLoads(host: ClassLoader, internalName: String): Boolean =
            try {
                Class.forName(internalName.replace('/', '.'), false, host)
                true
            } catch (_: ClassNotFoundException) {
                false
            } catch (_: LinkageError) {
                false
            }
    }
}

/**
 * Sends an interpreted `invokestatic` to a host class instead, when the host has a counterpart for a static
 * method whose interpreted body cannot run on it: e.g. an Android-only Kotlin file facade (`X_androidKt`) whose
 * `actual` on the host lives in a differently-named facade. Returns the host owner's internal name, or null to
 * keep the normal resolution. Consulted on every `invokestatic`, so it must reject cheaply.
 */
/** Told when a contained peer override failed; see [Vm]'s `peerFailure`. [className] is the interpreted class. */
fun interface PeerFailurePolicy {
    fun onFailure(peer: Any, className: String, method: String, error: Throwable)
}

fun interface StaticRedirect {
    fun hostOwner(owner: String, name: String, descriptor: String): String?
}

/**
 * Makes one class name resolve to another's interpreted class: [target] returns the internal name [internalName]
 * should share, or null for none. The two names then share ONE [VmClass] (one initialization, one set of
 * statics), e.g. every Android library's `R` standing in for the app's, which holds the same table. Only for
 * classes nothing inspects by name or identity; consulted once per name.
 */
fun interface ClassAlias {
    fun target(internalName: String): String?
}

/**
 * A stack-based interpreter for JVM class-file bytecode. It parses classes from [source] that [policy] marks
 * interpretable, runs their methods instruction by instruction (see [Interpreter]), and routes every other
 * call through [bridge]. Interpreted code never reaches the host class loader; access to classes the policy
 * excludes is mediated by the bridge.
 *
 * Interpreted calls recurse on the host call stack, so deep interpreted recursion is bounded by the host stack
 * size. The VM is **multi-threaded**: a program's threads run on real host threads (a `Thread` an interpreted
 * program starts is a real thread whose `run` re-enters here), each with its own execution state ([Interpreter]
 * keeps its frame stack thread-local), so they genuinely run in parallel. The shared state below — the class
 * cache, method-resolution cache, class-initialization, per-object peers, and object monitors — is made
 * thread-safe accordingly. It is a best-effort concurrency model, not a hardened JMM: `synchronized`,
 * `wait`/`notify`, and the `java.util.concurrent` primitives (bridged to the real runtime) work, but raw
 * non-`volatile` field visibility is relaxed.
 */
class Vm(
    private val source: ClassBytesSource = ClassBytesSource.fromClasspath(),
    private val policy: InterpretPolicy = InterpretPolicy.DEFAULT,
    internal val bridge: NativeBridge = ReflectiveBridge(),
    /** Produces the real peer objects that let platform code invoke interpreted overrides. */
    internal val peerFactory: PeerFactory = AsmPeerFactory(),
    /** When > 0, a `java.lang.Thread` the program constructs is given this stack size (bytes). Interpreted
     *  recursion runs on the host thread stack, so a spawned thread needs a generous stack like the main run
     *  thread; the default host stack (a few hundred KB) overflows far shallower. 0 = use the host default
     *  (jvm-interp's own tests, the preview). Covers `new Thread(...)`; executor-pool threads and interpreted
     *  `Thread` subclasses keep the host default. */
    private val threadStackSize: Long = 0,
    /** See [StaticRedirect]; null (the default) never redirects. */
    internal val staticRedirect: StaticRedirect? = null,
    /** See [ClassAlias]; null (the default) aliases nothing. */
    private val classAlias: ClassAlias? = null,
    /**
     * Fixed results for platform (bridged) instance methods, keyed `name + descriptor`: a call interpreted code
     * makes to one of these on a real object returns the value instead of running the method. A preview sets
     * `isInEditMode()Z` to true, the convention custom views use to skip what cannot run in a design tool.
     * Empty (the default) changes nothing and costs one check per bridged call.
     */
    internal val constantMethods: Map<String, Any?> = emptyMap(),
    /**
     * When set, an interpreted override that platform code invokes through a peer (a custom view's `onMeasure`,
     * `onDraw`, ...) is CONTAINED: a throw, or running past [peerStepBudget], is reported here and the peer falls
     * back to the real superclass implementation (or a zero for an abstract one), so one broken view degrades
     * instead of failing the whole frame. Null (the default) lets failures propagate.
     */
    private val peerFailure: PeerFailurePolicy? = null,
    /** Instructions one contained peer call may run (0 = unlimited); only with [peerFailure]. */
    private val peerStepBudget: Long = 0,
) {
    /** See [ProgramResources]; null (the default) leaves every resource lookup to the host. */
    @Volatile var programResources: ProgramResources? = null

    private val classes = java.util.concurrent.ConcurrentHashMap<String, VmClass>()
    private val interpreter = Interpreter(this)
    private val reflection = InterpretedReflection(this)
    private val proxies = InterpretedProxies(this, reflection)
    internal val handles = InterpretedHandles(this, reflection)
    private val services = InterpretedServices(this)

    /** Calls [name][descriptor] on [receiver], an interpreter value (an interpreted object, a lambda, or a real
     *  object), with [args] in the interpreter's form, by virtual dispatch as `invokevirtual` would. */
    internal fun callVirtual(receiver: Any?, name: String, descriptor: String, args: List<Any?>): Any? =
        interpreter.dispatchVirtual(name, descriptor, receiver, args)

    /** The class a value of [descriptor] has as reflection reports it: an interpreted type's stand-in. */
    internal fun classForDescriptor(descriptor: String): Class<*> = reflection.classOfDesc(descriptor)

    /** Stored for a name known NOT to be interpreted (bridged or absent): [classes] is a [java.util.concurrent
     *  .ConcurrentHashMap], which cannot hold a null value, so [resolve] uses this sentinel and maps it back to
     *  null. */
    private val notInterpreted = VmClass("", null, emptyList(), 0, emptyList(), emptyList())

    /** Monitors for bridged (real) objects used as a lock (`synchronized(someRealList)`); interpreted values
     *  carry their monitor on the object itself. Guarded by `this` map's own reference. */
    private val bridgedMonitors = IdentityHashMap<Any, VmMonitor>()

    /** Real enum classes standing for interpreted enums, by internal name (see [enumPeerClass]). */
    private val enumPeerClasses = java.util.concurrent.ConcurrentHashMap<String, Class<*>>()

    /** The classes an enum's shared peer forwards to, by the enum's internal name (see [enumOverrideSources]):
     *  cached because the peer shape is rebuilt for every constant the enum constructs. */
    private val enumConstantClasses = java.util.concurrent.ConcurrentHashMap<String, List<VmClass>>()

    /**
     * [peerSpec] per class, and [overridableMethods] per real supertype set. Both depend only on class
     * structure, yet were recomputed for every interpreted object that gets a peer: each view an inflate
     * creates reflected over its whole real superclass chain (`getDeclaredMethods` on View, TextView, ...),
     * which profiled at about half of a Material layout's inflate on a device. Keyed by the [VmClass] object,
     * so a class [forgetClasses] reloads gets a spec of its own.
     */
    private val peerSpecs = java.util.concurrent.ConcurrentHashMap<VmClass, PeerSpec>()
    private val overridableBySupers = java.util.concurrent.ConcurrentHashMap<List<Class<*>>, Map<String, Candidate>>()

    /** The compiler-generated array of an enum's constants, in ordinal order (see [enumConstantPeers]). */
    private val ENUM_VALUES_FIELD = "\$VALUES"

    /** `java.lang.Enum(String name, int ordinal)` — the constructor every enum constant runs, and so the super
     *  constructor of every enum peer. */
    private val ENUM_SUPER_CTOR = "(Ljava/lang/String;I)V"

    /** `Thread(ThreadGroup, Runnable, String, long stackSize)` — the one public constructor that takes a stack
     *  size; every other Thread construction is remapped to it when [threadStackSize] is set. */
    private val THREAD_STACK_CTOR =
        "(Ljava/lang/ThreadGroup;Ljava/lang/Runnable;Ljava/lang/String;J)V"

    /** Names auto-generated threads when the program supplied none (the stack-size constructor, unlike the
     *  no-name ones, requires a non-null name). */
    private val threadCounter = AtomicInteger()

    /** Calls interpreted code made into real code (a static or instance method of a bridged class), for
     *  attributing a run's time: each is a reflective call with its arguments converted, far dearer than an
     *  interpreted instruction. A plain counter written from every thread, so approximate under contention. */
    @Volatile var bridgedCalls: Long = 0
        private set

    /** Total bytecode instructions the interpreter has executed (diagnostics / throughput measurement). */
    val steps: Long get() = interpreter.steps

    /** Request cancellation of a running program from another thread: the interpreter loop observes it within a
     *  few thousand instructions and unwinds with a [VmInterruptedException]. A program blocked in a bridged
     *  call (reading stdin, sleeping) does not observe this — the host also interrupts the run thread to break
     *  such a blocking call. One-shot: a cancelled [Vm] should not be reused. */
    fun requestCancel() {
        interpreter.cancelRequested = true
    }

    /** Run [body] with the interpreter applying [types] (reified type-parameter name → JVM internal name) to
     *  any `reifiedOperationMarker` it executes — the mechanism that runs a reified inline function without the
     *  compiler having inlined it. The substitution is per-thread; nested reified executions on one thread are
     *  not supported (the inner clobbers the outer's map, restored on exit). */
    internal fun <T> withReifiedTypes(types: Map<String, String>, body: () -> T): T =
        interpreter.withReifiedTypes(types, body)

    private val loader: ClassLoader = Vm::class.java.classLoader

    init {
        installPlatformStandIns()
        bridge.defaultMethodHost { iface, target -> peerFactory.defaultMethodHost(iface, target) }
    }
    private val peerDispatch = PeerDispatch { peer, vmObject, name, descriptor, args ->
        val obj = vmObject as VmObject
        // Link the peer to its interpreted instance on the first dispatch. A real superclass constructor can
        // call an overridden method while the peer is still being constructed (ImageView's constructor calls
        // setImageDrawable), and the override may hand `this` back to platform code — which must resolve to this
        // peer-under-construction, not a second, no-argument peer built before initPeer records this one.
        if (obj.peer == null) obj.peer = peer
        val sink = peerFactory.peerExceptionSink
        val contain = peerFailure
        if (contain != null) {
            try {
                if (peerStepBudget > 0) interpreter.withStepBudget(peerStepBudget) { runInterpretedOverride(obj, name, descriptor, args) }
                else runInterpretedOverride(obj, name, descriptor, args)
            } catch (t: Throwable) {
                if (t is VmInterruptedException) throw t
                contain.onFailure(peer, obj.vmClass.name.replace('/', '.'), name, t)
                superOrZero(peer, name, descriptor, args)
            }
        } else if (sink == null) {
            try {
                runInterpretedOverride(obj, name, descriptor, args)
            } catch (t: Throwable) {
                InterpretedEscapes.record(t)
                throw t
            }
        } else {
            // A concrete-class peer is a GENERATED subclass whose overridden methods dispatch here with no
            // bytecode-level guard (only the proxy path self-guards in AsmPeerFactory). When platform code
            // invokes such an override during a preview layout/measure/draw pass and the interpreted body
            // throws, letting it propagate crashes the process (the arm64 3.9.2 Interpreter.step CCE, via a
            // Compose CarouselPagerState override). Route it to the sink and return a type-correct zero so the
            // preview degrades instead. A console run leaves the sink null so genuine failures propagate.
            try {
                runInterpretedOverride(obj, name, descriptor, args)
            } catch (t: Throwable) {
                sink(t)
                zeroForReturn(Descriptors.returnType(descriptor))
            }
        }
    }

    /** The real superclass implementation of [name] on [peer] (its generated `super$` trampoline), else a zero. */
    private fun superOrZero(peer: Any, name: String, descriptor: String, args: Array<Any?>): Any? {
        val trampoline = peer.javaClass.methods.firstOrNull {
            it.name == "super$" + name && it.parameterCount == args.size &&
                org.objectweb.asm.Type.getMethodDescriptor(it) == descriptor
        }
        return if (trampoline != null) runCatching { trampoline.invoke(peer, *args) }.getOrElse { zeroForReturn(Descriptors.returnType(descriptor)) }
        else zeroForReturn(Descriptors.returnType(descriptor))
    }

    /** Run [body] with at most [budget] more interpreted instructions on this thread; past it, interpreted code
     *  throws [VmStepBudgetException]. Nested budgets keep the tighter one. */
    fun <T> withStepBudget(budget: Long, body: () -> T): T = interpreter.withStepBudget(budget, body)

    /** A type-correct zero for a method whose return descriptor is [retDesc], handed back to platform code when
     *  a guarded peer override fails (see [peerDispatch]). Boxed to match the primitive the generated peer
     *  method unboxes — an `Int` for a `boolean`/`char` return would mis-unbox — so it mirrors
     *  [AsmPeerFactory]'s proxy-path zero rather than [Descriptors.defaultValue]. */
    private fun zeroForReturn(retDesc: String): Any? = when (retDesc) {
        "V" -> null
        "Z" -> false
        "C" -> 0.toChar()
        "B" -> 0.toByte()
        "S" -> 0.toShort()
        "I" -> 0
        "J" -> 0L
        "F" -> 0f
        "D" -> 0.0
        else -> null // object or array
    }

    /** The interpreted [VmClass] for [internalName], or null when it should be bridged (platform/absent).
     *  [computeIfAbsent] canonicalizes: exactly one [VmClass] instance exists per name even under concurrent
     *  first use, so identity-keyed state (init, resolution cache, monitor) is never split across duplicates. */
    internal fun resolve(internalName: String): VmClass? {
        classes[internalName]?.let { return it.takeIf { c -> c !== notInterpreted } }
        classAlias?.target(internalName)?.takeIf { it != internalName }?.let { target ->
            // Resolved outside computeIfAbsent: the target's own resolution would be a recursive update.
            val shared = resolve(target) ?: notInterpreted
            return (classes.putIfAbsent(internalName, shared) ?: shared).takeIf { it !== notInterpreted }
        }
        val resolved = classes.computeIfAbsent(internalName) { name ->
            if (!policy.interpret(name)) return@computeIfAbsent notInterpreted
            val bytes = source.bytesFor(name) ?: return@computeIfAbsent notInterpreted
            val cn = ClassNode()
            val t0 = System.nanoTime()
            ClassReader(bytes).accept(cn, ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG)
            VmProfile.parseNanos.addAndGet(System.nanoTime() - t0)
            VmProfile.parseCount.incrementAndGet()
            VmProfile.parseBytes.addAndGet(bytes.size.toLong())
            VmClass(
                cn.name,
                cn.superName,
                cn.interfaces ?: emptyList(),
                cn.access,
                cn.methods ?: emptyList(),
                cn.fields ?: emptyList(),
                cn.signature,
                cn.visibleAnnotations ?: emptyList(),
                cn.permittedSubclasses ?: emptyList(),
                cn.recordComponents?.map { it.name to it.descriptor } ?: emptyList(),
            )
        }
        return resolved.takeIf { it !== notInterpreted }
    }

    /**
     * Interprets a stand-in for each platform class newer Java bytecode needs that this host's runtime does not
     * have: `java.lang.Record` (every record's superclass, Android 14), `java.lang.MatchException` (what an
     * exhaustive pattern `switch` throws, Android 16), and `ScopedValue` and `StructuredTaskScope`, which Android
     * has at no API level. Without the first a record could not be constructed at all on an older device. A host that has the class keeps its own, so `instanceof Record` and what a `catch` sees
     * are the real thing there. [force] installs them regardless, which is how a desktop test runs this path.
     */
    internal fun installPlatformStandIns(force: Boolean = false) {
        for ((name, make) in PlatformStandIns.ALL) {
            if (force || runCatching { loadReal(name) }.isFailure) make().forEach { defineSynthetic(it) }
        }
    }

    /** Registers [cn], a class the VM generated itself (an annotation's implementation, see
     *  [InterpretedReflection]), so it resolves and runs like one read from the classpath. */
    internal fun defineSynthetic(cn: ClassNode): VmClass {
        val cls = VmClass(cn.name, cn.superName, cn.interfaces ?: emptyList(), cn.access, cn.methods ?: emptyList(),
            cn.fields ?: emptyList(), cn.signature, cn.visibleAnnotations ?: emptyList())
        return classes.putIfAbsent(cn.name, cls) ?: cls
    }

    /**
     * Forgets the classes whose internal names [match], so the next use reads them from the source again (with
     * fresh statics). For data-only classes whose bytes were replaced, such as regenerated `R` classes: running
     * code that still holds one of their instances keeps the old class.
     */
    fun forgetClasses(match: (String) -> Boolean) {
        classes.keys.removeIf(match)
        resolveCache.clear() // a kept class may have resolved a method to a forgotten superclass
        epoch++
        peerSpecs.keys.removeIf { match(it.name) }
    }

    /** The [VmMonitor] for a `synchronized`/`wait`/`notify` on [ref]: attached to the object itself for an
     *  interpreted value, and to an identity-keyed side table for a bridged real object. One monitor per
     *  object, created lazily. */
    internal fun monitorFor(ref: Any?): VmMonitor = when (ref) {
        null -> throw VmException(NullPointerException("synchronized/wait/notify on null"))
        is VmObject -> ref.monitor ?: synchronized(ref) {
            ref.monitor ?: VmMonitor().also { ref.monitor = it }
        }

        is VmClass -> ref.monitor ?: synchronized(ref) {
            ref.monitor ?: VmMonitor().also { ref.monitor = it }
        }

        is VmArray -> ref.monitor ?: synchronized(ref) {
            ref.monitor ?: VmMonitor().also { ref.monitor = it }
        }
        // A class literal of an INTERPRETED type is its reflection `Class`; route it to that type's VmClass
        // monitor so `synchronized(T.class)` and a `static synchronized` method on `T` lock the same monitor.
        // A genuine (real) `Class` falls through to the bridged-object table.
        is Class<*> -> peerFactory.interpretedNameOf(ref)?.let { resolve(it) }
            ?.let { monitorFor(it) }
            ?: synchronized(bridgedMonitors) { bridgedMonitors.getOrPut(ref) { VmMonitor() } }

        else -> synchronized(bridgedMonitors) { bridgedMonitors.getOrPut(ref) { VmMonitor() } }
    }

    // ---- public entry points ----------------------------------------------------------------------

    /** Invoke a static method and return its (marshalled) result. Args use the interpreter's value conventions.
     *  An interpreted exception that escapes the method surfaces as a real throwable (see [surfacing]). */
    fun invokeStatic(
        owner: String,
        name: String,
        descriptor: String,
        args: List<Any?> = emptyList()
    ): Any? = surfacing {
        val cls = resolve(owner)
            ?: return@surfacing bridge.invokeStatic(owner, name, descriptor, args)
        ensureInitialized(cls)
        val m = findInHierarchy(cls, name, descriptor)?.second
            ?: throw VmUnsupportedException("no static method $owner.$name$descriptor")
        // A returned interpreted object is handed to the (real) caller as its peer.
        toReal(interpreter.execute(cls, m, receiver = null, args = args))
    }

    /** Construct an object of [owner]: an interpreted class runs its `<init>`, a bridged class is built by the
     *  [NativeBridge]. */
    fun construct(owner: String, descriptor: String, args: List<Any?> = emptyList()): Any =
        surfacing {
            val cls = resolve(owner)
                ?: return@surfacing bridgeConstruct(owner, descriptor, args)
                    ?: throw VmUnsupportedException("construction of $owner returned no instance")
            ensureInitialized(cls)
            val obj = newInstance(cls)
            val ctor = cls.declaredMethod("<init>", descriptor)
                ?: throw VmUnsupportedException("no constructor $owner.<init>$descriptor")
            interpreter.execute(cls, ctor, receiver = obj, args = args)
            obj
        }

    /** Invoke through a [VmMethodView]: marshal real-convention arguments in by the declared parameter
     *  descriptors, run the method (a constructor allocates first), and marshal the result out by the return
     *  descriptor, converting an interpreted instance to its peer. */
    internal fun invokeView(
        declaring: VmClass,
        node: org.objectweb.asm.tree.MethodNode,
        receiver: Any?,
        args: List<Any?>,
        paramDescs: List<String>,
        returnDesc: String,
    ): Any? = surfacing {
        ensureInitialized(declaring)
        val vmArgs = args.mapIndexed { i, a -> Marshalling.realToVm(a, paramDescs[i]) }
        if (node.name == "<init>") {
            val obj = newInstance(declaring)
            interpreter.execute(declaring, node, obj, vmArgs)
            return@surfacing toReal(obj)
        }
        val vmReceiver = receiver?.let { Marshalling.realToVm(it) }
        val result = interpreter.execute(declaring, node, vmReceiver, vmArgs)
        Marshalling.vmToReal(toReal(result), returnDesc)
    }

    /** Run [body], turning an interpreted exception that reached the top of the call into a real throwable: a
     *  thrown real [Throwable] is rethrown as-is, and an interpreted one ([VmObject], necessarily over a real
     *  `Throwable` supertype) surfaces as its peer, which IS that real throwable — so the caller sees the
     *  program's own exception type and message. Anything else is wrapped so callers still get a failure rather
     *  than an opaque internal signal. */
    private inline fun <T> surfacing(body: () -> T): T =
        try {
            body()
        } catch (ve: VmException) {
            when (val v = ve.value) {
                is Throwable -> throw v
                is VmObject -> throw (peerOf(v) as? Throwable
                    ?: RuntimeException("uninterpreted exception escaped: ${v.vmClass.name}"))

                else -> throw RuntimeException("uninterpreted exception escaped: $v")
            }
        }

    // ---- peers (real objects for interpreted instances) -------------------------------------------

    /** Convert a value bound for platform code: an interpreted object becomes its peer, an interpreted array a
     *  real array, everything else passes through. */
    internal fun toReal(value: Any?): Any? = when (value) {
        is VmObject -> peerOf(value)
        is VmArray -> toRealArray(value)
        else -> value
    }

    /** A real Java array mirroring the interpreted array, reused across calls and refreshed from the current
     *  interpreted contents each time, so it can be synced back after a platform call ([syncArraysBack]). */
    private fun toRealArray(arr: VmArray): Any {
        val mirror = arr.realMirror
            ?: java.lang.reflect.Array.newInstance(
                realComponentType(arr.elementDescriptor),
                arr.length
            ).also { arr.realMirror = it }
        for (i in 0 until arr.length) java.lang.reflect.Array.set(mirror, i, realElement(arr.data[i], arr.elementDescriptor))
        return mirror
    }

    /** What an interpreted array's element is in its real mirror: a lambda as the proxy of its functional
     *  interface the bridge would pass it as on its own (a real `Function1[]` holds nothing else), an
     *  interpreted object as its peer, a small primitive as its own wrapper. */
    private fun realElement(element: Any?, elementDescriptor: String): Any? =
        if (element is VmLambda) bridge.realElement(element, elementDescriptor)
        else Marshalling.toRealArg(toReal(element), elementDescriptor)

    /** Copy each argument array's real mirror back into the interpreted array after a platform call, so an
     *  in-place mutation (sort, fill, arraycopy into it) is visible to interpreted code. Nested arrays recurse. */
    private fun syncArraysBack(vmArgs: List<Any?>) {
        vmArgs.forEach { if (it is VmArray) syncBack(it) }
    }

    private fun syncBack(arr: VmArray) {
        val mirror = arr.realMirror ?: return
        for (i in 0 until arr.length) {
            val element = arr.data[i]
            if (element is VmArray) { syncBack(element); continue } // the mirror element is this nested array's own mirror
            val real = java.lang.reflect.Array.get(mirror, i)
            // A lambda the platform left in place stays the lambda, not the proxy that stood for it over there.
            if (element is VmLambda && real === bridge.realElement(element, arr.elementDescriptor)) continue
            arr.data[i] = Marshalling.realToVm(real, arr.elementDescriptor)
        }
    }

    // ---- bridge invocation (marshals interpreter values, then syncs argument arrays back) ----------

    internal fun bridgeStatic(
        owner: String,
        name: String,
        descriptor: String,
        vmArgs: List<Any?>
    ): Any? {
        bridgedCalls++
        val real = vmArgs.map { toReal(it) }
        interceptReflection(null, owner, name, descriptor, real)?.let { return it.value }
        return bridge.invokeStatic(owner, name, descriptor, real).also { syncArraysBack(vmArgs) }
    }

    /**
     * Runs the default method [name][descriptor] of one of [proxy]'s interfaces on it, skipping the interpreted
     * override that is making this `super` call. A Kotlin class implementing an interface whose method has a
     * body gets a compiler-written override that only calls the interface's (KSP's `SymbolProcessor.finish`,
     * which most processors never write themselves).
     */
    private fun proxyDefault(proxy: Any, name: String, descriptor: String, vmArgs: List<Any?>): Any? {
        val seen = HashSet<Class<*>>()
        val queue = ArrayDeque(proxy.javaClass.interfaces.toList())
        var target: java.lang.reflect.Method? = null
        while (queue.isNotEmpty() && target == null) {
            val iface = queue.removeFirst()
            if (!seen.add(iface)) continue
            target = iface.declaredMethods.firstOrNull { it.isDefault && it.name == name && Type.getMethodDescriptor(it) == descriptor }
            queue.addAll(iface.interfaces)
        }
        if (target == null) {
            // `super.equals(o)` and its siblings reach `Object`, which a Proxy does not extend usefully: its
            // own would call back into the override. They are Object's, on the peer as the instance's identity.
            when (name + descriptor) {
                "equals(Ljava/lang/Object;)Z" -> return if (toReal(vmArgs[0]) === proxy) 1 else 0
                "hashCode()I" -> return System.identityHashCode(proxy)
                TO_STRING -> return ((proxy as? VmPeer)?.vmObject() as? VmObject)?.let { defaultToString(it) } ?: proxy.toString()
            }
        }
        val method = target ?: throw VmUnsupportedException("no default method $name$descriptor on ${proxy.javaClass.interfaces.joinToString { it.name }}")
        val params = Descriptors.paramTypes(descriptor)
        val real = vmArgs.mapIndexed { i, a -> Marshalling.toRealArg(toReal(a), params[i]) }.toTypedArray()
        val result = try {
            java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, *real)
        } catch (e: VmException) {
            throw e
        } catch (e: VmUnsupportedException) {
            throw e
        } catch (e: VmInterruptedException) {
            throw e
        } catch (e: Throwable) {
            throw VmException(e)
        }
        return Marshalling.realToVm(result, Descriptors.returnType(descriptor))
    }

    private fun driverManager(name: String, descriptor: String, args: List<Any?>): Reflected? = try {
        when (name + descriptor) {
            // The driver is the program's own object when it registered one: handed back as that, not as the
            // peer the platform held for it.
            "getDriver(Ljava/lang/String;)Ljava/sql/Driver;" -> Reflected(Marshalling.realToVm(java.sql.DriverManager.getDriver(args[0] as String?)))
            "getConnection(Ljava/lang/String;)Ljava/sql/Connection;" -> Reflected(java.sql.DriverManager.getConnection(args[0] as String?))
            "getConnection(Ljava/lang/String;Ljava/util/Properties;)Ljava/sql/Connection;" ->
                Reflected(java.sql.DriverManager.getConnection(args[0] as String?, args[1] as java.util.Properties?))
            "getConnection(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/sql/Connection;" ->
                Reflected(java.sql.DriverManager.getConnection(args[0] as String?, args[1] as String?, args[2] as String?))
            "getDrivers()Ljava/util/Enumeration;" ->
                Reflected(java.util.Collections.enumeration(java.sql.DriverManager.getDrivers().toList().map { Marshalling.realToVm(it) }))
            "deregisterDriver(Ljava/sql/Driver;)V" -> Reflected(java.sql.DriverManager.deregisterDriver(args[0] as java.sql.Driver?).let { null })
            else -> null
        }
    } catch (e: java.sql.SQLException) {
        throw VmException(e)
    }

    private val internalNames = java.util.concurrent.ConcurrentHashMap<Class<*>, String>()

    /** [cls]'s internal name (`java/util/ArrayList`), kept per class: it is asked on every bridged call. */
    private fun internalNameOf(cls: Class<*>): String =
        internalNames[cls] ?: cls.name.replace('.', '/').also { internalNames[cls] = it }

    internal fun bridgeVirtual(
        receiver: Any,
        name: String,
        descriptor: String,
        vmArgs: List<Any?>
    ): Any? {
        bridgedCalls++
        // A var handle over interpreted storage works on the interpreter's own values, so it is answered before
        // anything is converted for real code (which would also make a peer for every object it is handed).
        if (receiver is VmVarHandle) return receiver.invoke(name, descriptor, vmArgs)
        if (receiver is VmFieldUpdater) return receiver.invoke(name, descriptor, vmArgs)
        // A `super` call into an interface's default method, on a peer that is a Proxy: it has no generated
        // `super$` trampoline to run the default with, so the default is invoked on it directly.
        if (name.startsWith(SUPER_PREFIX) && java.lang.reflect.Proxy.isProxyClass(receiver.javaClass)) {
            return proxyDefault(receiver, name.removePrefix(SUPER_PREFIX), descriptor, vmArgs)
        }
        val real = vmArgs.map { toReal(it) }
        interceptReflection(receiver, internalNameOf(receiver.javaClass), name, descriptor, real)?.let { return it.value }
        return bridge.invokeVirtual(receiver, name, descriptor, real)
            .also { syncArraysBack(vmArgs) }
    }

    /** Carries a reflection-interception result (the value may legitimately be null). The value goes straight
     *  to the interpreted caller, bypassing the bridge's own marshalling, so a PRIMITIVE result must already be
     *  in the interpreter's computational form (`Z`/`B`/`C`/`S` as an [Int], see [Marshalling.realPrimToVm]).
     *  A real wrapper pushed into a primitive slot is silently read as zero. */
    private class Reflected(val value: Any?)

    /**
     * Intercepts the reflection a class can perform on an INTERPRETED type — there is no real `Class` for such a
     * type, so the runtime substitutes a [PeerFactory.reflectionClass] and services these operations against the
     * interpreter. Returns a [Reflected] holder when handled, or null to let the call bridge normally. Covers the
     * `loadClass` / `Class.forName` / `asSubclass` / `Constructor.newInstance` chain a framework uses to
     * instantiate a class named by a resource (e.g. CoordinatorLayout's `app:layout_behavior`).
     */
    private fun interceptReflection(
        receiver: Any?,
        owner: String,
        name: String,
        descriptor: String,
        args: List<Any?>
    ): Reflected? {
        // ClassLoader.loadClass("a.b.C") -> the reflection Class for an interpreted C (else null: a real class).
        if (receiver is ClassLoader && name == "loadClass" && descriptor == "(Ljava/lang/String;)Ljava/lang/Class;") {
            val internal = (args.getOrNull(0) as? String)?.replace('.', '/') ?: return null
            return classForInterpreted(internal)?.let { Reflected(it) }
        }
        // Class.forName("a.b.C") / forName("a.b.C", init, loader).
        if (owner == "java/lang/Class" && receiver == null && name == "forName") {
            val internal = (args.getOrNull(0) as? String)?.replace('.', '/') ?: return null
            return classForInterpreted(internal)?.let { Reflected(it) }
        }
        programResources?.let { resources ->
            programResource(resources, receiver, owner, name, descriptor, args)?.let { return it }
            // Service providers and message bundles on the program's classpath (see [InterpretedServices]).
            if (receiver == null && (owner == "java/util/ServiceLoader" || owner == "java/util/ResourceBundle")) {
                services.intercept(resources, owner, name, args).let { if (it !== InterpretedServices.NOT_HANDLED) return Reflected(it) }
            }
        }
        // Class.asSubclass(Base.class) on a reflection Class: verify against the interpreted hierarchy.
        if (receiver is Class<*> && name == "asSubclass") {
            val recvName = peerFactory.interpretedNameOf(receiver) ?: return null
            val target = args.getOrNull(0) as? Class<*> ?: return null
            val targetName = peerFactory.interpretedNameOf(target)
            val ok = if (targetName != null) resolve(recvName)?.let {
                isSubtype(
                    it,
                    targetName
                )
            } == true else true
            if (ok) return Reflected(receiver)
            throw ClassCastException("$recvName is not assignable to ${targetName ?: target.name}")
        }

        // Class.getName()/getTypeName()/getSimpleName()/toString() on a class standing for an INTERPRETED type
        // name THAT type, not the generated stand-in (`dev.ide.jvm.reflect.a_b_C_R7`) or, for an enum, its peer
        // (`dev.ide.jvm.peers.a_b_E_Peer3`), neither of which any part of the program named. A logged type
        // name, an error message quoting a class, and `Class.forName(x.getClass().getName())` (which resolves
        // back through this interception) all read these.
        if (receiver is Class<*> && descriptor == "()Ljava/lang/String;") {
            peerFactory.interpretedNameOf(receiver)?.let { internal ->
                when (name) {
                    "getName", "getTypeName" -> return Reflected(internal.replace('/', '.'))
                    "getSimpleName" -> return Reflected(simpleNameOf(internal))
                    "getCanonicalName" -> return Reflected(canonicalNameOf(internal))
                    "toString" -> return Reflected(classToStringOf(internal))
                }
            }
        }
        // The same question asked of the Kotlin view of that class: `Foo::class.qualifiedName` is answered by
        // the (bridged) Kotlin runtime from the real Class it wraps, which is the stand-in. An annotation
        // processor looks its annotation up by exactly this name, and found nothing under the stand-in's.
        if (receiver is kotlin.jvm.internal.ClassBasedDeclarationContainer && receiver is kotlin.reflect.KClass<*> &&
            descriptor == "()Ljava/lang/String;" && (name == "getQualifiedName" || name == "getSimpleName")
        ) {
            peerFactory.interpretedNameOf(receiver.jClass)?.let { internal ->
                return Reflected(if (name == "getSimpleName") simpleNameOf(internal).ifEmpty { null } else canonicalNameOf(internal))
            }
        }

        // Class.isInstance(o) / isAssignableFrom(c) / cast(o) on a class standing for an INTERPRETED type,
        // answered from the interpreted hierarchy: the stand-in's own hierarchy is bare `Object`, so the real
        // call denies every interpreted subtype. `getClass()` hands this class to the program, which makes
        // `x.getClass().isInstance(x)` and a container's type match against a bean class arrive here.
        if (receiver is Class<*> && (name == "isInstance" || name == "isAssignableFrom" || name == "cast")) {
            val recvName = peerFactory.interpretedNameOf(receiver) ?: return null
            val arg = args.getOrNull(0)
            val instance =
                if (name == "isAssignableFrom") null else (arg as? VmPeer)?.vmObject() as? VmObject
            val fromName =
                if (name == "isAssignableFrom") (arg as? Class<*>)?.let { peerFactory.interpretedNameOf(it) }
                else instance?.vmClass?.name
            // Only the VM creates instances of an interpreted type, so a real class or a real object is never
            // one: an argument that names no interpreted type answers false instead of bridging.
            val assignable = fromName?.let { f -> resolve(f)?.let { isSubtype(it, recvName) } } == true
            if (name != "cast") return Reflected(Marshalling.realPrimToVm(assignable))
            if (arg == null) return Reflected(null)
            // The cast's result re-enters interpreted code, so it is the interpreted instance rather than the
            // peer the argument arrived as.
            if (assignable) return Reflected(instance ?: arg)
            throw VmException(
                ClassCastException(
                    "cannot cast ${(fromName ?: arg.javaClass.name).replace('/', '.')} to " +
                        recvName.replace('/', '.'),
                ),
            )
        }
        // java.lang.reflect.Proxy over an interpreted interface, whose class literal the real Proxy rejects as
        // "not an interface": the VM makes the proxy itself ([InterpretedProxies]).
        if (owner == "java/lang/reflect/Proxy" && receiver == null) {
            val result = when (name) {
                "newProxyInstance" -> proxies.newProxyInstance(args.getOrNull(1) as? Array<*>, args.getOrNull(2))
                "getInvocationHandler" -> proxies.invocationHandlerOf(args.getOrNull(0))
                "isProxyClass" -> (args.getOrNull(0) as? Class<*>)?.let { peerFactory.interpretedNameOf(it) }
                    ?.let { Marshalling.realPrimToVm(proxies.isProxyClassName(it)) } ?: InterpretedReflection.NOT_HANDLED
                else -> InterpretedReflection.NOT_HANDLED
            }
            if (result !== InterpretedReflection.NOT_HANDLED) return Reflected(result)
        }
        // `java.sql.DriverManager` hands out only the drivers its CALLER's class loader can see, and a call
        // forwarded through reflection has the reflection machinery for a caller: every driver the program
        // registered was hidden from it ("No suitable driver"). Called from here, the caller is the VM.
        if (receiver == null && owner == "java/sql/DriverManager") {
            driverManager(name, descriptor, args)?.let { return it }
        }
        // Method handles: found on an interpreted class, or invoked (see [InterpretedHandles]).
        if (receiver is java.lang.invoke.MethodHandle || receiver is java.lang.invoke.MethodHandles.Lookup ||
            (receiver == null && (owner == "java/lang/invoke/MethodHandles" ||
                (name == "newUpdater" && owner.startsWith("java/util/concurrent/atomic/"))))
        ) {
            handles.intercept(receiver, owner, name, descriptor, args).let { if (it !== InterpretedHandles.NOT_HANDLED) return Reflected(it) }
        }
        // Members, supertypes, generic signatures and annotations of an interpreted type, and the use of a
        // mirrored Method/Field: see [InterpretedReflection].
        reflection.intercept(receiver, name, descriptor, args).let { if (it !== InterpretedReflection.NOT_HANDLED) return Reflected(it) }
        // Constructor.newInstance(args) on a reflection-class constructor: run the interpreted constructor.
        if (receiver is java.lang.reflect.Constructor<*> && name == "newInstance") {
            val internal = peerFactory.interpretedNameOf(receiver.declaringClass) ?: return null
            val ctorArgs = (args.getOrNull(0) as? Array<*>)?.toList() ?: emptyList()
            return Reflected(constructReflectively(internal, ctorArgs, Type.getConstructorDescriptor(receiver)))
        }
        // Array.newInstance(C, length) / (C, dimensions) where C is the reflection class STANDING FOR an
        // interpreted type: a real array of that stand-in could hold nothing the program creates (its elements
        // are interpreted instances, or their peers, never the stand-in itself), so the array is the
        // interpreter's own, with the interpreted element type. This is how Spring's
        // ConcurrentReferenceHashMap allocates its segment table: `(Segment[]) newInstance(Segment.class, n)`.
        if (owner == "java/lang/reflect/Array" && receiver == null && name == "newInstance") {
            val component = args.getOrNull(0) as? Class<*> ?: return null
            val element = interpretedElementDescriptor(component) ?: return null // a real component type
            val dims = when (val d = args.getOrNull(1)) {
                is Int -> intArrayOf(d)
                is IntArray -> d.takeIf { it.isNotEmpty() } ?: return null // let the real call raise its own error
                else -> return null
            }
            return Reflected(VmArray.multi("[".repeat(dims.size) + element, dims))
        }
        return null
    }

    /**
     * `getResource` / `getResourceAsStream` / `getResources` asked of a `Class` or a `ClassLoader` (and the
     * `ClassLoader.getSystemResource*` statics), answered from the program's classpath first. Null when the
     * program has no such resource, which leaves the call to the host as before, so a bridged library's own
     * files still resolve.
     */
    private fun programResource(
        resources: ProgramResources,
        receiver: Any?,
        owner: String,
        name: String,
        descriptor: String,
        args: List<Any?>,
    ): Reflected? {
        val system = receiver == null && owner == "java/lang/ClassLoader"
        val kind = when {
            !(receiver is Class<*> || receiver is ClassLoader || system) -> return null
            descriptor == "(Ljava/lang/String;)Ljava/net/URL;" &&
                name == (if (system) "getSystemResource" else "getResource") -> 0
            descriptor == "(Ljava/lang/String;)Ljava/io/InputStream;" &&
                name == (if (system) "getSystemResourceAsStream" else "getResourceAsStream") -> 1
            descriptor == "(Ljava/lang/String;)Ljava/util/Enumeration;" && receiver !is Class<*> &&
                name == (if (system) "getSystemResources" else "getResources") -> 2
            else -> return null
        }
        val asked = args.getOrNull(0) as? String ?: return null
        // A Class resolves a name against its own package unless it starts with `/`; a loader takes it as is.
        val path = when {
            receiver !is Class<*> -> asked
            asked.startsWith("/") -> asked.substring(1)
            else -> {
                val self = peerFactory.interpretedNameOf(receiver) ?: receiver.name.replace('.', '/')
                val pkg = self.substringBeforeLast('/', "")
                if (pkg.isEmpty()) asked else "$pkg/$asked"
            }
        }
        val found = runCatching { resources.find(path) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return when (kind) {
            0 -> Reflected(found.first())
            // Uncached, so a jar the run closes (or the user rebuilds) is not held open by the URL handler.
            1 -> runCatching { found.first().openConnection().apply { useCaches = false }.getInputStream() }
                .getOrNull()?.let { Reflected(it) }
            else -> {
                val host = runCatching {
                    val real = if (system) bridge.invokeStatic(owner, name, descriptor, args)
                    else bridge.invokeVirtual(receiver!!, name, descriptor, args)
                    (real as? java.util.Enumeration<*>)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                Reflected(java.util.Collections.enumeration((found + host).distinct()))
            }
        }
    }

    /** The simple name `Class.getSimpleName` reports for interpreted internal name [internalName]: the last
     *  `$`-separated segment, empty for an anonymous class (whose segment is all digits) and with a local
     *  class's leading digits stripped. */
    internal fun simpleNameOf(internalName: String): String =
        internalName.substringAfterLast('/').substringAfterLast('$').dropWhile { it.isDigit() }

    /** `a.b.Outer.Inner` for interpreted internal name `a/b/Outer$Inner`; null for an anonymous or local class,
     *  which has no canonical name. */
    internal fun canonicalNameOf(internalName: String): String? {
        val nested = internalName.substringAfterLast('/').split('$')
        if (nested.any { it.isEmpty() || it[0].isDigit() }) return null
        return internalName.replace('/', '.').replace('$', '.')
    }

    /** What `Class.toString` reports for interpreted internal name [internalName]: `class a.b.C`, or
     *  `interface a.b.I` for an interface (which an annotation type also is). */
    private fun classToStringOf(internalName: String): String {
        val isInterface = resolve(internalName)?.let { it.access and Opcodes.ACC_INTERFACE != 0 } == true
        return (if (isInterface) "interface " else "class ") + internalName.replace('/', '.')
    }

    /** The interpreted element descriptor an array-component [Class] stands for: `Ldev/ide/Foo;` for the
     *  reflection class of an interpreted type, `[Ldev/ide/Foo;` for an array of one (what `Foo[].class`
     *  yields), or null when the component type is real. */
    private fun interpretedElementDescriptor(component: Class<*>): String? = when {
        component.isArray -> interpretedElementDescriptor(component.componentType)?.let { "[$it" }
        else -> peerFactory.interpretedNameOf(component)?.let { "L$it;" }
    }

    /** The real [Class] that stands for interpreted type [internalName] in reflection (its stub constructors
     *  mirror the interpreted class's public constructors), or null when the type is not interpreted. An ARRAY
     *  name (`[Ldev/ide/Foo;`) stands for an interpreted type when its element type does, and is then a real
     *  array of the element's reflection class, so `Foo[].class.getComponentType() == Foo.class`. */
    internal fun classForInterpreted(internalName: String): Class<*>? {
        if (internalName.startsWith("[")) {
            val element = internalName.substring(1)
            val elementName = when {
                element.startsWith("[") -> element // a nested array
                element.startsWith("L") -> element.substring(1, element.length - 1)
                else -> return null // a primitive element type: the array class is a real one
            }
            return classForInterpreted(elementName)?.let { arrayClassOf(it) }
        }
        val cls = resolve(internalName) ?: return null
        // An interpreted ENUM's class literal is its PEER class, which is a real enum: `EnumSet.allOf(E.class)`,
        // `new EnumMap<>(E.class)`, `Enum.valueOf(E.class, …)` and `E.class.getEnumConstants()` all work off
        // `Class.isEnum()` and the `values()` universe, which the reflection stand-in below cannot answer. It is
        // also the class the constants' peers report from `getClass()`, so `x.getClass() == E.class` holds as it
        // does for real.
        enumBaseOf(cls)?.let { return enumPeerClass(it) }
        val (public, hidden) = cls.methods.filter { it.name == "<init>" }
            .partition { it.access and Opcodes.ACC_PUBLIC != 0 }
        return peerFactory.reflectionClass(internalName, public.map(::realizedCtorDescriptor), hidden.map(::realizedCtorDescriptor))
    }

    internal fun realizedCtorDescriptor(ctor: org.objectweb.asm.tree.MethodNode): String =
        "(" + Descriptors.paramTypes(ctor.desc).joinToString("") { p -> realizeType(p) } + ")V"

    /** A parameter descriptor with any INTERPRETED reference type replaced by `Object` (no real class exists for
     *  it), so a reflection-class stub constructor uses only loadable parameter types. */
    internal fun realizeType(t: String): String = when {
        t.startsWith("[") -> "[" + realizeType(t.substring(1))
        t.startsWith("L") -> if (resolve(
                t.substring(
                    1,
                    t.length - 1
                )
            ) != null
        ) "Ljava/lang/Object;" else t

        else -> t
    }

    /** Construct an interpreted instance of [internalName] for a reflective `newInstance`: pick the public
     *  constructor matching the argument count, marshal the real arguments in, run its `<init>`, and return the
     *  interpreted object (the interpreted caller uses it directly; it becomes a peer only if it later crosses to
     *  real code). */
    private fun constructReflectively(internalName: String, realArgs: List<Any?>, standInDescriptor: String? = null): Any = surfacing {
        val cls = resolve(internalName)
            ?: throw VmUnsupportedException("$internalName is not interpreted")
        ensureInitialized(cls)
        // The constructor the program picked, by the stand-in constructor it was handed: that one was declared
        // from exactly this descriptor. Failing that (a factory whose stand-in types parameters differently),
        // the first public one of the right arity, as before.
        val ctor = cls.methods.firstOrNull { it.name == "<init>" && realizedCtorDescriptor(it) == standInDescriptor }
            ?: cls.methods.firstOrNull {
            it.name == "<init>" && it.access and Opcodes.ACC_PUBLIC != 0 && Descriptors.paramTypes(
                it.desc
            ).size == realArgs.size
        }
            ?: throw VmUnsupportedException("no ${realArgs.size}-argument constructor on $internalName")
        val params = Descriptors.paramTypes(ctor.desc)
        val vmArgs = realArgs.mapIndexed { i, a -> Marshalling.realToVm(a, params[i]) }
        val obj = newInstance(cls)
        interpreter.execute(cls, ctor, obj, vmArgs)
        obj
    }

    internal fun bridgeConstruct(owner: String, descriptor: String, vmArgs: List<Any?>): Any? {
        val real = vmArgs.map { toReal(it) }
        if (threadStackSize > 0 && owner == "java/lang/Thread") {
            largeStackThread(descriptor, real)?.let { syncArraysBack(vmArgs); return it }
        }
        return bridge.construct(owner, descriptor, real).also { syncArraysBack(vmArgs) }
    }

    /** Construct a `java.lang.Thread` with the configured [threadStackSize] by remapping the constructor the
     *  program used to `Thread(ThreadGroup, Runnable, String, long)`, preserving whichever of group/runnable/
     *  name it supplied. Returns null (so the caller falls back to the plain construction) when the program
     *  already chose the stack-size constructor, or used a signature this does not recognize. The runnable is
     *  still proxied by the bridge, so an interpreted `Runnable` re-enters the interpreter as before. */
    private fun largeStackThread(descriptor: String, real: List<Any?>): Any? {
        if (descriptor == THREAD_STACK_CTOR) return null // the program set the stack size itself; respect it
        var group: Any? = null
        var runnable: Any? = null
        var name: Any? = null
        Descriptors.paramTypes(descriptor).forEachIndexed { i, p ->
            when (p) {
                "Ljava/lang/ThreadGroup;" -> group = real[i]
                "Ljava/lang/Runnable;" -> runnable = real[i]
                "Ljava/lang/String;" -> name = real[i]
                else -> return null // an unrecognized Thread constructor; fall back to plain construction
            }
        }
        // The stack-size constructor requires a non-null name; supply one when the program used a no-name form.
        val threadName = name ?: "Thread-${threadCounter.getAndIncrement()}"
        return bridge.construct(
            "java/lang/Thread",
            THREAD_STACK_CTOR,
            listOf(group, runnable, threadName, threadStackSize)
        )
    }

    /** The [Class] of an array component from its type descriptor. An INTERPRETED element type maps to its real
     *  supertype: the elements crossing the bridge are peers, which are instances of that supertype, not of the
     *  real class of the same name a host classpath may also carry (e.g. an interpreted enum's `$VALUES` handed
     *  to `enumEntries` — the peers extend `java.lang.Enum`). */
    internal fun realComponentType(descriptor: String): Class<*> = when (descriptor) {
        "I" -> Int::class.javaPrimitiveType!!
        "J" -> Long::class.javaPrimitiveType!!
        "F" -> Float::class.javaPrimitiveType!!
        "D" -> Double::class.javaPrimitiveType!!
        "Z" -> Boolean::class.javaPrimitiveType!!
        "B" -> Byte::class.javaPrimitiveType!!
        "C" -> Char::class.javaPrimitiveType!!
        "S" -> Short::class.javaPrimitiveType!!
        else -> if (descriptor.startsWith("[")) arrayClassOf(realComponentType(descriptor.substring(1))) else {
            val internalName = descriptor.substring(1, descriptor.length - 1)
            val cls = resolve(internalName)
            if (cls != null) loadReal(realSuperName(cls)) else loadReal(internalName)
        }
    }

    private val realArrayElements = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Whether an array of [elementDescriptor] is created as a REAL host array instead of a [VmArray]. It is when
     * no element could ever be an interpreter-only value: a primitive, a final platform class (`String`, the
     * boxes), or an array of those. A real array is one object on both sides of the bridge, so platform code
     * that keeps it (`list.add(a)`, `ByteBuffer.wrap(b)`, `Arrays.asList(a)`) and the program see each other's
     * writes, it crosses with no copy, and its primitives are stored unboxed. Any other element type (an
     * interpreted class, or a platform type an interpreted object or lambda can implement) stays a [VmArray],
     * whose elements are interpreter values and which crosses as a mirror copy.
     */
    internal fun isRealArrayElement(elementDescriptor: String): Boolean = when (elementDescriptor[0]) {
        '[' -> isRealArrayElement(elementDescriptor.substring(1))
        'L' -> realArrayElements.getOrPut(elementDescriptor) {
            val name = elementDescriptor.substring(1, elementDescriptor.length - 1)
            resolve(name) == null &&
                runCatching { java.lang.reflect.Modifier.isFinal(loadReal(name).modifiers) }.getOrDefault(false)
        }
        else -> true
    }

    /** A new array of [length] elements of [elementDescriptor], each at its type default: a real array or a
     *  [VmArray] as [isRealArrayElement] decides. A negative length and an exhausted heap are the program's to
     *  catch, so both are thrown as interpreted exceptions. */
    internal fun newArray(elementDescriptor: String, length: Int): Any {
        if (length < 0) throw VmException(NegativeArraySizeException(length.toString()))
        return try {
            if (isRealArrayElement(elementDescriptor)) {
                java.lang.reflect.Array.newInstance(realComponentType(elementDescriptor), length)
            } else VmArray.of(elementDescriptor, length)
        } catch (e: OutOfMemoryError) {
            throw VmException(e)
        }
    }

    /** A multi-dimensional array of type [arrayDescriptor] (`[[I`), allocating the dimensions [dims] gives and
     *  leaving any deeper ones null, as `new int[2][]` does. */
    internal fun newMultiArray(arrayDescriptor: String, dims: IntArray, depth: Int = 0): Any {
        val elementDescriptor = arrayDescriptor.substring(1)
        val arr = newArray(elementDescriptor, dims[depth])
        if (depth + 1 < dims.size) {
            for (i in 0 until dims[depth]) {
                val inner = newMultiArray(elementDescriptor, dims, depth + 1)
                @Suppress("UNCHECKED_CAST")
                if (arr is VmArray) arr.data[i] = inner else (arr as Array<Any?>)[i] = inner
            }
        }
        return arr
    }

    private val arrayTargetClasses = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** The real class an array type descriptor names (`[I`, `[[Ljava/lang/String;`), or null when its element
     *  type is interpreted or cannot be loaded, so no real class stands for it. */
    internal fun realArrayClass(arrayDescriptor: String): Class<*>? {
        val cached = arrayTargetClasses.getOrPut(arrayDescriptor) {
            val base = arrayDescriptor.trimStart('[')
            val interpreted = base.length > 1 && resolve(base.substring(1, base.length - 1)) != null
            if (interpreted) NO_REAL_CLASS
            else runCatching { realComponentType(arrayDescriptor) }.getOrNull() ?: NO_REAL_CLASS
        }
        return cached as? Class<*>
    }

    /**
     * Whether a [VmArray] whose elements are [element] is an instance of the array type whose elements are
     * [target] (both type descriptors): array types are covariant in a reference element type and invariant in a
     * primitive one (JLS 4.10.3). A pair that cannot be decided (a platform type that does not load here) is
     * accepted, since the compiler already checked the cast it emitted.
     */
    internal fun arrayElementAssignable(element: String, target: String): Boolean = when {
        element == target -> true
        element.length == 1 || target.length == 1 -> false
        target == "Ljava/lang/Object;" -> true
        element[0] == '[' ->
            if (target[0] == '[') arrayElementAssignable(element.substring(1), target.substring(1))
            else target == "Ljava/lang/Cloneable;" || target == "Ljava/io/Serializable;"
        target[0] == '[' -> false
        else -> {
            val from = element.substring(1, element.length - 1)
            val to = target.substring(1, target.length - 1)
            val fromClass = resolve(from)
            when {
                fromClass != null -> isSubtype(fromClass, to) || isRealInstance(fromClass, to)
                resolve(to) != null -> false // a platform class is never a subtype of an interpreted one
                else -> realClassOrNull(to)?.let { t -> realClassOrNull(from)?.let { f -> t.isAssignableFrom(f) } } ?: true
            }
        }
    }

    /**
     * Whether [value] may be stored into a [VmArray] of [elementDescriptor] (`aastore`'s check, which raises
     * `ArrayStoreException`). Only a pairing the VM can decide for certain is refused: an interpreted object
     * against either kind of element type, and a platform object against a platform element type. Anything
     * else (a lambda, a platform object standing for an interpreted type) is accepted as before.
     */
    internal fun arrayAccepts(elementDescriptor: String, value: Any?): Boolean {
        if (value == null || elementDescriptor == "Ljava/lang/Object;") return true
        if (elementDescriptor[0] == '[') {
            return when (value) {
                is VmArray -> arrayElementAssignable(value.elementDescriptor, elementDescriptor.substring(1))
                is VmObject, is VmLambda -> false
                else -> if (value.javaClass.isArray) realArrayClass(elementDescriptor)?.isInstance(value) ?: true else false
            }
        }
        val name = elementDescriptor.substring(1, elementDescriptor.length - 1)
        return when (value) {
            is VmObject -> isSubtype(value.vmClass, name) || isRealInstance(value.vmClass, name)
            is VmArray -> name == "java/lang/Cloneable" || name == "java/io/Serializable"
            is VmLambda -> true
            else -> if (resolve(name) != null) true
            else realClassOrNull(name)?.isInstance(value) ?: true
        }
    }

    /** The real array class with [component] as its component type. A nested array's element type is resolved
     *  through [realComponentType] rather than by loading the descriptor's own name, because an interpreted
     *  element type has no real class of that name to load, and a host classpath that happens to carry one
     *  carries the wrong class (the elements crossing the bridge are peers of the interpreted type's real
     *  supertype). Allocating an empty array names the class on every runtime, unlike `Class.arrayType`, which
     *  is API 33+ on Android. */
    private fun arrayClassOf(component: Class<*>): Class<*> =
        java.lang.reflect.Array.newInstance(component, 0).javaClass

    /** Create the peer for [o] at the interpreted `super(...)` call into a real supertype, invoking that exact
     *  superclass constructor with the given (interpreter-representation) arguments. A trivial class (no real
     *  supertype behavior) gets no peer. */
    internal fun initPeer(o: VmObject, superDescriptor: String, superArgs: List<Any?>) {
        if (o.peer != null) return
        val spec = peerSpec(o.vmClass)
        if (spec.isTrivial) return
        val realArgs = Descriptors.paramTypes(superDescriptor)
            .mapIndexed { i, d -> Marshalling.toRealArg(toReal(superArgs[i]), d) }
        // Guard so concurrent threads publish one peer for the object. createPeer runs the real super
        // constructor, which may dispatch an overridden method back into the interpreter and link o.peer to the
        // peer under construction (see peerDispatch); that re-entry is on this same thread and the intrinsic
        // lock is reentrant, so it never self-deadlocks. Assign only if that link did not already happen, so the
        // two references stay the same object.
        synchronized(o) {
            if (o.peer != null) return
            val created = peerFactory.createPeer(o, spec, peerDispatch, superDescriptor, realArgs)
            if (o.peer == null) o.peer = created
        }
    }

    /** The real peer for [o], created lazily with the real superclass's no-argument constructor when the object
     *  never reached [initPeer] (a class over `Object` handed to platform code). Guarded so concurrent threads
     *  share one peer. */
    internal fun peerOf(o: VmObject): Any {
        o.peer?.let { return it }
        return synchronized(o) {
            o.peer ?: peerFactory.createPeer(
                o,
                peerSpec(o.vmClass),
                peerDispatch,
                "()V",
                emptyList()
            ).also { o.peer = it }
        }
    }

    /** Run the interpreted override [name]/[descriptor] on [o] when its peer method is called by platform code,
     *  marshalling the real arguments in and the result out. */
    private fun runInterpretedOverride(
        o: VmObject,
        name: String,
        descriptor: String,
        args: Array<Any?>
    ): Any? = surfacing {
        val params = Descriptors.paramTypes(descriptor)
        val vmArgs = args.mapIndexed { i, a -> Marshalling.realToVm(a, params[i]) }
        val (declaring, method) = findInHierarchy(o.vmClass, name, descriptor)
            ?: if (name + descriptor == TO_STRING) return@surfacing defaultToString(o)
            else throw VmUnsupportedException("no interpreted override $name$descriptor on ${o.vmClass.name}")
        val result = interpreter.execute(declaring, method, o, vmArgs)
        // An array of references is the interpreter's own too, and platform code needs a real one
        // (`ListResourceBundle` reading the `Object[][]` its subclass returns).
        val real = if (result is VmObject || result is VmArray) toReal(result) else Marshalling.vmToReal(
            result,
            Descriptors.returnType(descriptor)
        )
        refuseStandIn(o, name, real)
        real
    }

    /**
     * A program's own `ClassLoader` is asked for a class by platform code, typically as the parent of a dex
     * loader the program built, and its `loadClass`/`findClass` answered with an interpreted class's stand-in
     * (`dev.ide.jvm.reflect.a_b_C_R7`). ART accepts that only if the stand-in is named what was asked for, and
     * it never is, so the failure was `NoClassDefFoundError: ... returned class ..._R7 instead of a.b.C`, which
     * names a class nothing in the program wrote. An interpreted class exists only inside this VM, so no loader
     * ART calls can produce it: say so, and say what to do. `ClassNotFoundException` is also the answer that
     * lets the dex loader fall through to a copy of the class bundled in its own dex.
     */
    private fun refuseStandIn(owner: VmObject, name: String, result: Any?) {
        if ((name != "loadClass" && name != "findClass") || result !is Class<*> || owner.peer !is ClassLoader) return
        val interpreted = peerFactory.interpretedNameOf(result)?.replace('/', '.') ?: return
        throw ClassNotFoundException(
            "$interpreted is a class of the program being run, which exists only inside the console " +
                "interpreter, so a class loader that platform code calls cannot return it. Code loaded from a dex " +
                "at runtime has to carry its own copy of $interpreted (bundle it into the dex), or the project " +
                "can be an Android application, which runs on the device directly.",
        )
    }

    /** What `Object.toString()` (`Name@hash`) or `Throwable.toString()` (`Name: message`) answers for [o], with
     *  the interpreted class's name where the real method would print the peer's. */
    private fun defaultToString(o: VmObject): String {
        val name = o.vmClass.name.replace('/', '.')
        val peer = o.peer
        return if (peer is Throwable) peer.localizedMessage?.let { "$name: $it" } ?: name
        else name + "@" + Integer.toHexString(peer?.hashCode() ?: System.identityHashCode(o))
    }

    /** The peer shape for [vmClass]: its nearest real superclass, the real interfaces it declares, the
     *  real-supertype methods it overrides, and the abstract supertype methods it leaves unimplemented. An
     *  ENUM's constants all share ONE peer class (a real enum, whose `values()` universe is that enum's
     *  constants), so the shape is taken from the enum itself even for a constant with a body, and covers
     *  every body's overrides. */
    private fun peerSpec(vmClass: VmClass): PeerSpec =
        peerSpecs[vmClass] ?: computePeerSpec(vmClass).also { peerSpecs.putIfAbsent(vmClass, it) }

    private fun computePeerSpec(vmClass: VmClass): PeerSpec {
        val enumClass = enumBaseOf(vmClass)
        val shapeOf = enumClass ?: vmClass
        val superClass = loadReal(realSuperName(shapeOf))
        val interfaces = realInterfaceNames(shapeOf).map { loadReal(it) }
        val candidates = overridableMethods(superClass, interfaces)
        val implementors = enumClass?.let { enumOverrideSources(it) } ?: listOf(vmClass)
        val methods = ArrayList<PeerMethod>()
        val stubs = ArrayList<PeerMethod>()
        for ((_, candidate) in candidates) {
            when {
                implementors.any {
                    declaresInChain(
                        it,
                        candidate.method.name,
                        candidate.method.descriptor
                    )
                } -> methods.add(candidate.method)

                candidate.abstract -> stubs.add(candidate.method)
            }
        }
        // `Object.toString()` and `Throwable.toString()` print `getClass().getName()`, which on a peer is the
        // generated class (`dev.ide.jvm.peers.a_b_MyException_Peer1: message`). A class that leaves either in
        // place gets the override anyway, answered with the interpreted class's name ([defaultToString]), so a
        // printed object, a logged exception and a stack trace's first line name the program's own class.
        candidates[TO_STRING]?.method?.let { m ->
            if (m !in methods && (m.ownerInternalName == "java/lang/Object" || m.ownerInternalName == "java/lang/Throwable")) {
                methods.add(m)
            }
        }
        return PeerSpec(
            superClass,
            interfaces,
            methods,
            stubs,
            shapeOf.name,
            enumConstants = enumClass?.let { e -> { enumConstantPeers(e) } },
        )
    }

    /** The interpreted ENUM in [vmClass]'s chain — [vmClass] itself, or the enum a constant WITH A BODY belongs
     *  to (the compiler makes each such body a subclass of the enum) — or null when it is not an enum. `ACC_ENUM`
     *  alone does not identify it: the compiler marks those constant subclasses with it too, and only the enum
     *  itself extends `java.lang.Enum` directly. */
    private fun enumBaseOf(vmClass: VmClass): VmClass? {
        var c: VmClass? = vmClass
        while (c != null) {
            if (c.access and Opcodes.ACC_ENUM != 0 && c.superName == "java/lang/Enum") return c
            c = c.superName?.let { resolve(it) }
        }
        return null
    }

    /** The interpreted classes whose bodies one enum peer class must forward to: the enum, plus the
     *  constant-body subclasses its initializer instantiates. Because those constants share the enum's single
     *  peer class, a real supertype method ANY body implements has to be an override on that peer rather than an
     *  abstract stub — `enum Op implements IntBinaryOperator { PLUS { … }, TIMES { … } }` implements
     *  `applyAsInt` nowhere else. */
    private fun enumOverrideSources(enumClass: VmClass): List<VmClass> =
        enumConstantClasses.computeIfAbsent(enumClass.name) {
            val out = LinkedHashSet<VmClass>()
            out.add(enumClass)
            enumClass.declaredMethod("<clinit>", "()V")?.instructions?.toArray()?.forEach { insn ->
                if (insn.opcode == Opcodes.NEW) {
                    val created = resolve((insn as org.objectweb.asm.tree.TypeInsnNode).desc)
                    if (created != null && created.superName == enumClass.name) out.add(created)
                }
            }
            out.toList()
        }

    /** The peers of [enumClass]'s constants, ordinal-indexed, for its peer's `values()`. The constants come from
     *  the interpreted `$VALUES` array the compiler generates (falling back to the enum's own static fields of
     *  its type), and each already HAS its peer: a constant's constructor runs `super(name, ordinal)` into
     *  `java.lang.Enum`, which is where [initPeer] built the peer with that name and ordinal. Sorted by the
     *  peer's real ordinal, because the platform indexes the universe by it. */
    private fun enumConstantPeers(enumClass: VmClass): List<Any> {
        ensureInitialized(enumClass)
        val values = enumClass.statics[ENUM_VALUES_FIELD]
        val constants = if (values is VmArray) {
            values.data.filterIsInstance<VmObject>()
        } else {
            enumClass.staticFieldDescs.filterValues { it == "L${enumClass.name};" }
                .keys.mapNotNull { enumClass.statics[it] as? VmObject }
        }
        return constants.map { peerOf(it) }.sortedBy { (it as? Enum<*>)?.ordinal ?: 0 }
    }

    /** The real enum class that stands for interpreted enum [enumClass], generated on demand: an enum constant's
     *  constructor always calls `Enum(String, int)`, so the peer's super constructor is known without an
     *  instance. Cached per name — the class itself is cached by the factory, but the shape it is keyed on costs
     *  reflection over the real supertype to rebuild. */
    private fun enumPeerClass(enumClass: VmClass): Class<*> =
        enumPeerClasses.getOrPut(enumClass.name) {
            peerFactory.peerClass(peerSpec(enumClass), ENUM_SUPER_CTOR)
        }

    /** The first ancestor of [vmClass] that is not itself interpreted (a real superclass), or `Object`. */
    internal fun realSuperName(vmClass: VmClass): String {
        var c: VmClass? = vmClass
        while (c != null) {
            val sn = c.superName ?: return "java/lang/Object"
            val sc = resolve(sn) ?: return sn
            c = sc
        }
        return "java/lang/Object"
    }

    /** The real (non-interpreted) interfaces reachable anywhere in [vmClass]'s chain, including those an
     *  INTERPRETED interface extends (an interpreted `MonotonicFrameClock` extending the real
     *  `CoroutineContext.Element` makes every implementor an Element too). */
    private fun realInterfaceNames(vmClass: VmClass): Set<String> {
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        var c: VmClass? = vmClass
        while (c != null) {
            queue.addAll(c.interfaces)
            c = c.superName?.let { resolve(it) }
        }
        val seen = HashSet<String>()
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (!seen.add(n)) continue
            val ic = resolve(n)
            if (ic == null) out.add(n) else queue.addAll(ic.interfaces)
        }
        return out
    }

    /** Whether an interpreted class in [vmClass]'s chain declares instance field [name]. Distinguishes a field
     *  that lives on the VmObject from one inherited from a real supertype (which lives on the peer), regardless
     *  of the field-reference owner the compiler emitted. */
    internal fun vmDeclaresField(vmClass: VmClass, name: String): Boolean {
        var c: VmClass? = vmClass
        while (c != null) {
            if (name in c.instanceFieldDescs) return true
            c = c.superName?.let { resolve(it) }
        }
        return false
    }

    /** Whether the interpreted side provides an implementation the peer should forward to: a method in the
     *  class chain or an interpreted interface's default method (the frame-clock `key` case). */
    private fun declaresInChain(vmClass: VmClass, name: String, descriptor: String): Boolean =
        findInHierarchy(vmClass, name, descriptor) != null

    internal fun loadReal(internalName: String): Class<*> =
        Class.forName(internalName.replace('/', '.'), false, loader)

    private val realClasses = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * [loadReal], or null when the host has no such class, remembered either way.
     *
     * The misses are the point. Every `instanceof` and `checkcast` against a type the host does not have (any
     * interpreted class, tested on a value that is not one of its instances) asked the class loader again and
     * got a `ClassNotFoundException` built for it, stack trace and all. Interpreted calls nest on the host
     * stack, so that trace is thousands of frames deep: on a phone, walking it for a code generator's
     * `when (x) { is A -> .. is B -> .. }` chains was most of the run.
     */
    internal fun realClassOrNull(internalName: String): Class<*>? {
        val known = realClasses[internalName]
        if (known != null) return known as? Class<*>
        val loaded = try {
            loadReal(internalName)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }
        realClasses[internalName] = loaded ?: NO_CLASS
        return loaded
    }

    /** The real [Class] a `ldc` class-literal constant names. Only reference and array literals reach here (a
     *  primitive `.class` compiles to a static `TYPE` field read). An interpreted type is represented by its
     *  reflection class — the same object `loadClass`/`Class.forName` return for it and that
     *  [interceptReflection] recognises, so `X.class` and a reflectively-loaded `X` compare equal. */
    internal fun classLiteral(type: Type): Any = when {
        type.sort == Type.ARRAY -> classForInterpreted(type.descriptor)
            ?: Class.forName(type.descriptor.replace('/', '.'), false, loader)

        else -> classForInterpreted(type.internalName) ?: loadReal(type.internalName)
    }

    /** Whether an interpreted instance of [vmClass] is a [targetInternalName] by its REAL supertypes (the real
     *  superclass or a real interface, transitively). Complements the interpreted-hierarchy check in [isSubtype]
     *  so an `instanceof`/`checkcast` against a real interface reached through a bridged super resolves. */
    internal fun isRealInstance(vmClass: VmClass, targetInternalName: String): Boolean {
        val target = realClassOrNull(targetInternalName) ?: return false
        if (target.isAssignableFrom(loadReal(realSuperName(vmClass)))) return true
        return realInterfaceNames(vmClass).any { name -> realClassOrNull(name)?.let { target.isAssignableFrom(it) } == true }
    }

    /**
     * Whether a functional-interface value (a [VmLambda]) of [interfaceType] is a [target], for
     * `checkcast`/`instanceof`: its own interface or `Object`, or a SUPERTYPE of that interface, in the
     * interpreted hierarchy for a project `fun interface` and in the real one for a bridged interface. The
     * compiler emits such casts routinely: a `LifecycleEventObserver { _, e -> }` handed to
     * `Lifecycle.addObserver(LifecycleObserver)` is coerced with `checkcast LifecycleObserver` first, and a
     * lambda whose type is checked against only its exact interface fails it.
     */
    internal fun lambdaIsA(interfaceType: String, target: String): Boolean {
        if (target == "java/lang/Object" || target == interfaceType) return true
        resolve(interfaceType)?.let { return isSubtype(it, target) || isRealInstance(it, target) }
        val from = realClassOrNull(interfaceType) ?: return false
        val to = realClassOrNull(target) ?: return false
        return to.isAssignableFrom(from)
    }

    /** A candidate supertype method a peer may override, paired with whether it is abstract. */
    private class Candidate(val method: PeerMethod, val abstract: Boolean)

    /** The overridable methods (public or protected, non-final, non-static) reachable through [superClass] and
     *  [interfaces], keyed by name+descriptor so the most-derived declaration of each is kept once. A method a
     *  superclass declares FINAL blocks the signature entirely — the same signature reachable through an
     *  interface (Map.size vs kotlin AbstractMap's final size) must not become an override. */
    private fun overridableMethods(
        superClass: Class<*>,
        interfaces: List<Class<*>>
    ): Map<String, Candidate> =
        overridableBySupers.getOrPut(listOf(superClass) + interfaces) { computeOverridableMethods(superClass, interfaces) }

    private fun computeOverridableMethods(
        superClass: Class<*>,
        interfaces: List<Class<*>>
    ): Map<String, Candidate> {
        val out = LinkedHashMap<String, Candidate>()
        val blocked = HashSet<String>()
        fun consider(m: java.lang.reflect.Method) {
            val mod = m.modifiers
            if (java.lang.reflect.Modifier.isStatic(mod) || java.lang.reflect.Modifier.isPrivate(mod)) return
            if (!java.lang.reflect.Modifier.isPublic(mod) && !java.lang.reflect.Modifier.isProtected(
                    mod
                )
            ) return
            val descriptor = org.objectweb.asm.Type.getMethodDescriptor(m)
            val key = m.name + descriptor
            if (java.lang.reflect.Modifier.isFinal(mod)) {
                blocked.add(key); return
            }
            if (key in blocked) return
            val peerMethod = PeerMethod(
                m.name,
                descriptor,
                org.objectweb.asm.Type.getInternalName(m.declaringClass),
                m.declaringClass.isInterface
            )
            out.putIfAbsent(key, Candidate(peerMethod, java.lang.reflect.Modifier.isAbstract(mod)))
        }
        // The class chain is walked before the interfaces, so a final class method is recorded before the same
        // signature is seen abstract on an interface.
        // Its interfaces are collected as we go: an ABSTRACT superclass can leave an interface method
        // unimplemented, and that method is still the peer's to satisfy even though the interpreted class does
        // not name the interface itself. `GoogleFontImpl : AndroidFont(…)` is the case that surfaced it —
        // `AndroidFont` implements `Font` but declares neither `weight` nor `style`, so with only the class
        // chain and the class's OWN interfaces in scope, `Font.getWeight()` reached neither `methods` nor
        // `abstractStubs` and the peer inherited it still abstract: `AbstractMethodError` the first time
        // Compose's `FontMatcher` asked a downloadable font for its weight.
        val inheritedIfaces = ArrayList<Class<*>>()
        var c: Class<*>? = superClass
        while (c != null) {
            c.declaredMethods.forEach(::consider)
            inheritedIfaces.addAll(c.interfaces)
            c = c.superclass
        }
        val seenIfaces = HashSet<Class<*>>()
        val queue = ArrayDeque(interfaces + inheritedIfaces)
        while (queue.isNotEmpty()) {
            val iface = queue.removeFirst()
            if (!seenIfaces.add(iface)) continue
            iface.declaredMethods.forEach(::consider)
            queue.addAll(iface.interfaces)
        }
        return out
    }

    // ---- internals used by the interpreter --------------------------------------------------------

    /** A fresh [VmObject] with every instance field (this class + interpreted supers) defaulted. A volatile
     *  field's slot is an [AtomicReference] holder so its reads/writes get real
     *  volatile semantics (see [isVolatileInstanceField]).
     **/
    internal fun newInstance(cls: VmClass): VmObject = VmObject(cls, layoutOf(cls))

    /** [cls]'s instance-field layout, built on first use on top of its interpreted superclass's. */
    internal fun layoutOf(cls: VmClass): FieldLayout =
        cls.layout ?: FieldLayout(cls.superName?.let { resolve(it) }?.let { layoutOf(it) }, cls).also { cls.layout = it }

    /** Changes whenever a class is forgotten, so state resolved against the classes of a moment ago (a call
     *  site's target, a static field's cell) is resolved again. */
    @Volatile @JvmField internal var epoch: Int = 0

    /** Whether the interpreted class in [start]'s chain that DECLARES instance field [name] declares it
     *  `volatile` (so its slot is an AtomicReference holder). Mirrors [vmDeclaresField]'s walk. */
    internal fun isVolatileInstanceField(start: VmClass, name: String): Boolean {
        var c: VmClass? = start
        while (c != null) {
            if (name in c.instanceFieldDescs) return name in c.volatileInstanceFields
            c = c.superName?.let { resolve(it) }
        }
        return false
    }

    /** Run [cls]'s `<clinit>` once, lazily, superclass first, mirroring JVM class-initialization order and its
     *  concurrency rules (JLS 12.4.2): the first thread to reach an uninitialized class runs its initializer
     *  while other threads block until it completes; the initializing thread's own recursive initialization
     *  proceeds (a `<clinit>` that touches its own class), and a failed initializer marks the class erroneous. */
    internal fun ensureInitialized(cls: VmClass) {
        if (cls.initState == INIT_DONE) return
        val current = Thread.currentThread()
        synchronized(cls.initLock) {
            while (true) {
                when (cls.initState) {
                    INIT_DONE -> return
                    INIT_FAILED -> throw VmException(NoClassDefFoundError("Could not initialize ${cls.name}"))
                    INIT_INPROGRESS ->
                        if (cls.initThread === current) return // recursive init by the initializing thread
                        else try {
                            (cls.initLock as Object).wait()
                        } catch (e: InterruptedException) {
                            throw VmException(e)
                        }

                    else -> {
                        cls.initState = INIT_INPROGRESS; cls.initThread = current; break
                    }
                }
            }
        }
        var ok = false
        val depth = initDepth.get()
        val initT0 = System.nanoTime()
        val initSteps = interpreter.steps
        depth[0]++
        try {
            cls.superName?.let { resolve(it) }?.let { ensureInitialized(it) }
            cls.declaredMethod("<clinit>", "()V")
                ?.let { interpreter.execute(cls, it, receiver = null, args = emptyList()) }
            ok = true
        } finally {
            depth[0]--
            VmProfile.classInitialized(cls.name, System.nanoTime() - initT0, interpreter.steps - initSteps, outermost = depth[0] == 0)
            synchronized(cls.initLock) {
                cls.initState = if (ok) INIT_DONE else INIT_FAILED
                cls.initThread = null
                (cls.initLock as Object).notifyAll()
            }
        }
    }

    /** How many class initializations this thread is inside, so [VmProfile] counts nested time once. */
    private val initDepth = ThreadLocal.withInitial { IntArray(1) }

    private val TO_STRING = "toString()Ljava/lang/String;"

    /** Marks an array type that no real class stands for, in [arrayTargetClasses]. */
    private val NO_REAL_CLASS = Any()

    private class Resolved(val target: Pair<VmClass, org.objectweb.asm.tree.MethodNode>?)

    private val resolveCache =
        java.util.concurrent.ConcurrentHashMap<VmClass, java.util.concurrent.ConcurrentHashMap<String, Resolved>>()

    /** Resolve a method by walking [start]'s superclass chain (for static/special resolution and as the base of
     *  virtual dispatch). Returns the declaring class + method, or null when only a bridged/absent super has it.
     *  Memoized per (class, name+descriptor): the walk is deterministic and repeats on every call/recomposition.
     *  Concurrent maps so threads share the cache safely; a benign double-resolve of the same key is harmless. */
    internal fun findInHierarchy(
        start: VmClass,
        name: String,
        descriptor: String
    ): Pair<VmClass, org.objectweb.asm.tree.MethodNode>? = findInHierarchy(start, name, descriptor, name + descriptor)

    /** [findInHierarchy] for a caller that keeps [key] (`name + descriptor`) instead of building it per call. */
    internal fun findInHierarchy(
        start: VmClass,
        name: String,
        descriptor: String,
        key: String,
    ): Pair<VmClass, org.objectweb.asm.tree.MethodNode>? {
        val perClass = resolveCache[start] ?: resolveCache.getOrPut(start) { java.util.concurrent.ConcurrentHashMap() }
        perClass[key]?.let { return it.target }
        return findInHierarchyUncached(start, name, descriptor).also { perClass[key] = Resolved(it) }
    }

    private fun findInHierarchyUncached(
        start: VmClass,
        name: String,
        descriptor: String
    ): Pair<VmClass, org.objectweb.asm.tree.MethodNode>? {
        var c: VmClass? = start
        while (c != null) {
            val cur = c
            cur.declaredMethod(name, descriptor)?.let { return cur to it }
            c = cur.superName?.let { resolve(it) }
        }
        // interface default methods (interpreted interfaces only)
        return interfaceMethod(start, name, descriptor)
    }

    private fun interfaceMethod(
        cls: VmClass,
        name: String,
        descriptor: String
    ): Pair<VmClass, org.objectweb.asm.tree.MethodNode>? {
        val seen = HashSet<String>()
        val queue = ArrayDeque<String>()
        var c: VmClass? = cls
        while (c != null) {
            queue.addAll(c.interfaces); c = c.superName?.let { resolve(it) }
        }
        while (queue.isNotEmpty()) {
            val iface = queue.removeFirst()
            if (!seen.add(iface)) continue
            val ic = resolve(iface) ?: continue
            ic.declaredMethod(name, descriptor)?.takeIf { it.access and Opcodes.ACC_ABSTRACT == 0 }
                ?.let { return ic to it }
            queue.addAll(ic.interfaces)
        }
        return null
    }

    /** Whether an interpreted value of runtime type [fromClass] is assignable to internal type [target]
     *  (for `checkcast`/`instanceof`/exception matching over interpreted types). */
    internal fun isSubtype(fromClass: VmClass, target: String): Boolean {
        if (target == "java/lang/Object") return true
        val seen = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(fromClass.name)
        var c: VmClass? = fromClass
        // seed super chain + interfaces by name (names compared even for bridged supers)
        while (c != null) {
            if (c.name == target) return true
            queue.addAll(c.interfaces)
            val sn = c.superName
            if (sn != null && sn == target) return true
            c = sn?.let { resolve(it) }
        }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (!seen.add(n)) continue
            if (n == target) return true
            resolve(n)?.let { queue.addAll(it.interfaces); it.superName?.let(queue::add) }
        }
        return false
    }
}
