package dev.ide.debug.jdwp

import java.io.Closeable
import java.util.concurrent.TimeUnit

/** A class the VM has loaded: its ID, kind ([TypeTag]) and JNI signature (`Lcom/example/Main;`). */
data class LoadedClass(val typeTag: Int, val id: Long, val signature: String)

data class MethodInfo(val id: Long, val name: String, val signature: String, val modifiers: Int)

data class FieldInfo(val id: Long, val name: String, val signature: String, val modifiers: Int) {
    val isStatic: Boolean get() = modifiers and 0x0008 != 0
}

/** A method's code-index-to-line map, sorted by code index. */
class LineTable(val start: Long, val end: Long, val lines: List<Entry>) {
    data class Entry(val codeIndex: Long, val line: Int)

    /** The line holding [codeIndex]: the last entry at or before it. */
    fun lineAt(codeIndex: Long): Int? = lines.lastOrNull { it.codeIndex <= codeIndex }?.line

    /** The first code index of [line], where a breakpoint on that line goes. */
    fun firstCodeIndexOf(line: Int): Long? = lines.filter { it.line == line }.minOfOrNull { it.codeIndex }
}

/** A local variable: live for [length] code units from [codeIndex], stored in [slot]. */
data class LocalVariable(val codeIndex: Long, val name: String, val signature: String, val length: Int, val slot: Int) {
    fun isLiveAt(index: Long): Boolean = index >= codeIndex && index < codeIndex + length
}

data class StackFrame(val id: Long, val location: Location)

/** What the VM reports, one per event in a composite event packet. */
sealed class JdwpEvent {
    abstract val requestId: Int

    data class VmStart(override val requestId: Int, val thread: Long) : JdwpEvent()
    data class VmDeath(override val requestId: Int) : JdwpEvent()
    data class ClassPrepare(override val requestId: Int, val thread: Long, val loaded: LoadedClass, val status: Int) : JdwpEvent()
    data class Breakpoint(override val requestId: Int, val thread: Long, val location: Location) : JdwpEvent()
    data class Step(override val requestId: Int, val thread: Long, val location: Location) : JdwpEvent()
    data class Exception(
        override val requestId: Int, val thread: Long, val location: Location, val exception: Value, val catchLocation: Location?,
    ) : JdwpEvent()
    data class ThreadStart(override val requestId: Int, val thread: Long) : JdwpEvent()
    data class ThreadDeath(override val requestId: Int, val thread: Long) : JdwpEvent()
    data class Other(override val requestId: Int, val kind: Int) : JdwpEvent()
}

/** The events of one composite packet and the suspend policy they were sent under. */
data class EventSet(val suspendPolicy: Int, val events: List<JdwpEvent>)

/** Event kinds, suspend policies, step sizes and depths (JDWP constants). */
object Jdwp {
    const val EVENT_SINGLE_STEP = 1
    const val EVENT_BREAKPOINT = 2
    const val EVENT_EXCEPTION = 4
    const val EVENT_THREAD_START = 6
    const val EVENT_THREAD_DEATH = 7
    const val EVENT_CLASS_PREPARE = 8
    const val EVENT_VM_START = 90
    const val EVENT_VM_DEATH = 99

    const val SUSPEND_NONE = 0
    const val SUSPEND_EVENT_THREAD = 1
    const val SUSPEND_ALL = 2

    const val STEP_LINE = 1
    const val STEP_INTO = 0
    const val STEP_OVER = 1
    const val STEP_OUT = 2
}

/**
 * The debugger's side of a JDWP session: the commands it needs, typed. Blocking; call it from a worker thread.
 * Created by [attach], which reads the VM's ID sizes before anything else is sent.
 */
class JdwpVm private constructor(val connection: JdwpConnection) : Closeable {

    // ---- VirtualMachine (1) ----

    /** The VM's description, e.g. "Java Debug Wire Protocol (Reference Implementation) version ...". */
    fun description(): String = connection.reader(connection.command(1, 1)).string()

    fun classesBySignature(signature: String): List<LoadedClass> {
        val r = connection.reader(connection.command(1, 2, connection.writer().string(signature).toByteArray()))
        return List(r.int()) { LoadedClass(r.byte(), r.referenceTypeId(), signature).also { r.int() } }
    }

    fun allThreads(): List<Long> {
        val r = connection.reader(connection.command(1, 4))
        return List(r.int()) { r.objectId() }
    }

    fun suspendAll() { connection.command(1, 8) }

    fun resumeAll() { connection.command(1, 9) }

    /** End the program with [exitCode]. */
    fun exit(exitCode: Int) { connection.command(1, 10, connection.writer().int(exitCode).toByteArray()) }

    /** Let the program run on without the debugger (requests cleared, threads resumed). */
    fun dispose() { runCatching { connection.command(1, 6) } }

    // ---- ReferenceType (2), Method (6) ----

    fun signature(type: Long): String = connection.reader(connection.command(2, 1, connection.writer().referenceTypeId(type).toByteArray())).string()

    fun sourceFile(type: Long): String? =
        runCatching { connection.reader(connection.command(2, 7, connection.writer().referenceTypeId(type).toByteArray())).string() }.getOrNull()

    fun methods(type: Long): List<MethodInfo> {
        val r = connection.reader(connection.command(2, 5, connection.writer().referenceTypeId(type).toByteArray()))
        return List(r.int()) { MethodInfo(r.methodId(), r.string(), r.string(), r.int()) }
    }

    fun fields(type: Long): List<FieldInfo> {
        val r = connection.reader(connection.command(2, 4, connection.writer().referenceTypeId(type).toByteArray()))
        return List(r.int()) { FieldInfo(r.fieldId(), r.string(), r.string(), r.int()) }
    }

    fun staticValues(type: Long, fields: List<Long>): List<Value> {
        val w = connection.writer().referenceTypeId(type).int(fields.size)
        fields.forEach { w.fieldId(it) }
        val r = connection.reader(connection.command(2, 6, w.toByteArray()))
        return List(r.int()) { r.taggedValue() }
    }

    /** The superclass of a class, or null for `java.lang.Object` and interfaces. */
    fun superclass(type: Long): Long? =
        connection.reader(connection.command(3, 1, connection.writer().referenceTypeId(type).toByteArray())).referenceTypeId().takeIf { it != 0L }

    fun lineTable(type: Long, method: Long): LineTable? = runCatching {
        val r = connection.reader(connection.command(6, 1, connection.writer().referenceTypeId(type).methodId(method).toByteArray()))
        val start = r.long(); val end = r.long()
        LineTable(start, end, List(r.int()) { LineTable.Entry(r.long(), r.int()) }.sortedBy { it.codeIndex })
    }.getOrNull()

    /** The method's local variables, or empty when it was compiled without them (no `-g`) or is native. */
    fun variableTable(type: Long, method: Long): List<LocalVariable> = runCatching {
        val r = connection.reader(connection.command(6, 2, connection.writer().referenceTypeId(type).methodId(method).toByteArray()))
        r.int() // argument count
        List(r.int()) { LocalVariable(r.long(), r.string(), r.string(), r.int(), r.int()) }
    }.getOrDefault(emptyList())

    // ---- ObjectReference (9), StringReference (10), ArrayReference (13) ----

    fun typeOf(obj: Long): LoadedClass {
        val r = connection.reader(connection.command(9, 1, connection.writer().objectId(obj).toByteArray()))
        val tag = r.byte(); val id = r.referenceTypeId()
        return LoadedClass(tag, id, signature(id))
    }

    fun fieldValues(obj: Long, fields: List<Long>): List<Value> {
        val w = connection.writer().objectId(obj).int(fields.size)
        fields.forEach { w.fieldId(it) }
        val r = connection.reader(connection.command(9, 2, w.toByteArray()))
        return List(r.int()) { r.taggedValue() }
    }

    fun stringValue(str: Long): String = connection.reader(connection.command(10, 1, connection.writer().objectId(str).toByteArray())).string()

    fun arrayLength(array: Long): Int = connection.reader(connection.command(13, 1, connection.writer().objectId(array).toByteArray())).int()

    fun arrayValues(array: Long, first: Int, length: Int): List<Value> {
        val r = connection.reader(connection.command(13, 2, connection.writer().objectId(array).int(first).int(length).toByteArray()))
        val tag = r.byte()
        val count = r.int()
        val primitive = tag.toChar() in "ZBCSIJFD"
        return List(count) { if (primitive) r.untaggedValue(tag) else r.taggedValue() }
    }

    // ---- ThreadReference (11), StackFrame (16) ----

    fun threadName(thread: Long): String = connection.reader(connection.command(11, 1, connection.writer().objectId(thread).toByteArray())).string()

    fun resumeThread(thread: Long) { connection.command(11, 3, connection.writer().objectId(thread).toByteArray()) }

    /** The thread's frames, innermost first. The thread must be suspended. */
    fun frames(thread: Long, start: Int = 0, count: Int = -1): List<StackFrame> {
        val r = connection.reader(connection.command(11, 6, connection.writer().objectId(thread).int(start).int(count).toByteArray()))
        return List(r.int()) { StackFrame(r.frameId(), r.location()) }
    }

    /** Values of [slots] (slot number to the variable's signature) in [frame] of a suspended [thread]. */
    fun frameValues(thread: Long, frame: Long, slots: List<Pair<Int, String>>): List<Value> {
        val w = connection.writer().objectId(thread).frameId(frame).int(slots.size)
        slots.forEach { (slot, signature) -> w.int(slot).byte(signature[0].code) }
        val r = connection.reader(connection.command(16, 1, w.toByteArray()))
        return List(r.int()) { r.taggedValue() }
    }

    /** `this` in [frame], or [Value.Null] in a static method. */
    fun thisObject(thread: Long, frame: Long): Value =
        connection.reader(connection.command(16, 3, connection.writer().objectId(thread).frameId(frame).toByteArray())).taggedValue()

    // ---- EventRequest (15) ----

    /** Ask for an event when a class matching [classPattern] (`com.example.*`, or an exact name) is prepared. */
    fun requestClassPrepare(classPattern: String, suspendPolicy: Int = Jdwp.SUSPEND_ALL): Int =
        setRequest(Jdwp.EVENT_CLASS_PREPARE, suspendPolicy) { byte(5).string(classPattern) }

    fun requestBreakpoint(location: Location, suspendPolicy: Int = Jdwp.SUSPEND_ALL): Int =
        setRequest(Jdwp.EVENT_BREAKPOINT, suspendPolicy) { byte(7).location(location) }

    /** One line step of [thread] in [depth] ([Jdwp.STEP_INTO], [Jdwp.STEP_OVER], [Jdwp.STEP_OUT]). Fires once. */
    fun requestStep(thread: Long, depth: Int, suspendPolicy: Int = Jdwp.SUSPEND_ALL): Int =
        setRequest(Jdwp.EVENT_SINGLE_STEP, suspendPolicy, modifiers = 2) {
            byte(10).objectId(thread).int(Jdwp.STEP_LINE).int(depth)
            byte(1).int(1) // count: once
        }

    /** Uncaught exceptions (and caught ones when [caught]). */
    fun requestException(caught: Boolean, uncaught: Boolean = true, suspendPolicy: Int = Jdwp.SUSPEND_ALL): Int =
        setRequest(Jdwp.EVENT_EXCEPTION, suspendPolicy) { byte(8).referenceTypeId(0).boolean(caught).boolean(uncaught) }

    fun clearRequest(eventKind: Int, requestId: Int) {
        runCatching { connection.command(15, 2, connection.writer().byte(eventKind).int(requestId).toByteArray()) }
    }

    private fun setRequest(kind: Int, suspendPolicy: Int, modifiers: Int = 1, body: PacketWriter.() -> Unit): Int {
        val w = connection.writer().byte(kind).byte(suspendPolicy).int(modifiers)
        w.body()
        return connection.reader(connection.command(15, 1, w.toByteArray())).int()
    }

    // ---- Events ----

    /** The next event set, or null when none arrives within [timeoutMs] or the VM is gone ([isGone]). */
    fun nextEvents(timeoutMs: Long): EventSet? {
        val data = connection.events.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
        if (data === JdwpConnection.END_OF_EVENTS) {
            connection.events.put(data) // stays at the head for every later call
            return null
        }
        return parseEvents(data)
    }

    /** True once the connection has ended (the program exited or the socket closed). */
    val isGone: Boolean get() = connection.closed

    private fun parseEvents(data: ByteArray): EventSet {
        val r = connection.reader(data)
        val policy = r.byte()
        val count = r.int()
        val events = ArrayList<JdwpEvent>(count)
        for (n in 0 until count) {
            val kind = r.byte()
            val request = r.int()
            events += when (kind) {
                Jdwp.EVENT_VM_START -> JdwpEvent.VmStart(request, r.objectId())
                Jdwp.EVENT_VM_DEATH -> JdwpEvent.VmDeath(request)
                Jdwp.EVENT_SINGLE_STEP -> JdwpEvent.Step(request, r.objectId(), r.location())
                Jdwp.EVENT_BREAKPOINT -> JdwpEvent.Breakpoint(request, r.objectId(), r.location())
                Jdwp.EVENT_EXCEPTION -> {
                    val thread = r.objectId(); val at = r.location(); val ex = r.taggedValue()
                    val catchAt = r.location().takeIf { it.classId != 0L }
                    JdwpEvent.Exception(request, thread, at, ex, catchAt)
                }
                Jdwp.EVENT_THREAD_START -> JdwpEvent.ThreadStart(request, r.objectId())
                Jdwp.EVENT_THREAD_DEATH -> JdwpEvent.ThreadDeath(request, r.objectId())
                Jdwp.EVENT_CLASS_PREPARE -> {
                    val thread = r.objectId(); val tag = r.byte(); val id = r.referenceTypeId(); val sig = r.string()
                    JdwpEvent.ClassPrepare(request, thread, LoadedClass(tag, id, sig), r.int())
                }
                // A kind this client never requests: its body can't be skipped without parsing it, so the rest
                // of the packet is left unread.
                else -> {
                    events += JdwpEvent.Other(request, kind)
                    break
                }
            }
        }
        return EventSet(policy, events)
    }

    override fun close() = connection.close()

    companion object {
        /** Attach over [connection]: reads the VM's ID sizes, which every later command depends on. */
        fun attach(connection: JdwpConnection): JdwpVm {
            val r = connection.reader(connection.command(1, 7))
            connection.sizes = IdSizes(r.int(), r.int(), r.int(), r.int(), r.int())
            return JdwpVm(connection)
        }
    }
}
