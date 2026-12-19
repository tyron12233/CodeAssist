package dev.ide.debug.jdwp

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * The sizes, in bytes, of the IDs this VM uses (`VirtualMachine.IDSizes`). Every ID on the wire is written at its
 * kind's size, so nothing can be encoded or decoded before the client has asked for them.
 */
class IdSizes(
    val fieldId: Int,
    val methodId: Int,
    val objectId: Int,
    val referenceTypeId: Int,
    val frameId: Int,
) {
    companion object {
        /** Before `IDSizes` is answered. Only commands without IDs are sent while these are in use. */
        val PROVISIONAL = IdSizes(8, 8, 8, 8, 8)
    }
}

/** Builds a command's data: big-endian, IDs at the VM's sizes, strings as a length-prefixed UTF-8 run. */
class PacketWriter(private val sizes: IdSizes) {
    private val bytes = ByteArrayOutputStream()
    private val out = DataOutputStream(bytes)

    fun byte(v: Int) = apply { out.writeByte(v) }
    fun boolean(v: Boolean) = apply { out.writeByte(if (v) 1 else 0) }
    fun int(v: Int) = apply { out.writeInt(v) }
    fun long(v: Long) = apply { out.writeLong(v) }
    fun string(v: String) = apply {
        val utf8 = v.toByteArray(Charsets.UTF_8)
        out.writeInt(utf8.size); out.write(utf8)
    }

    fun objectId(v: Long) = id(v, sizes.objectId)
    fun referenceTypeId(v: Long) = id(v, sizes.referenceTypeId)
    fun methodId(v: Long) = id(v, sizes.methodId)
    fun fieldId(v: Long) = id(v, sizes.fieldId)
    fun frameId(v: Long) = id(v, sizes.frameId)

    fun location(v: Location) = apply {
        byte(v.typeTag); referenceTypeId(v.classId); methodId(v.methodId); long(v.codeIndex)
    }

    private fun id(v: Long, size: Int) = apply {
        for (shift in (size - 1) downTo 0) out.writeByte((v ushr (shift * 8)).toInt())
    }

    fun toByteArray(): ByteArray = bytes.toByteArray()
}

/** Reads a reply's or an event's data; the counterpart of [PacketWriter]. */
class PacketReader(private val data: ByteArray, private val sizes: IdSizes) {
    private var pos = 0

    val remaining: Int get() = data.size - pos

    fun byte(): Int = data[pos++].toInt() and 0xFF
    fun boolean(): Boolean = byte() != 0
    fun short(): Int = (byte() shl 8) or byte()
    fun int(): Int = (byte() shl 24) or (byte() shl 16) or (byte() shl 8) or byte()
    fun long(): Long = (int().toLong() shl 32) or (int().toLong() and 0xFFFFFFFFL)
    fun string(): String {
        val length = int()
        val s = String(data, pos, length, Charsets.UTF_8)
        pos += length
        return s
    }

    fun objectId(): Long = id(sizes.objectId)
    fun referenceTypeId(): Long = id(sizes.referenceTypeId)
    fun methodId(): Long = id(sizes.methodId)
    fun fieldId(): Long = id(sizes.fieldId)
    fun frameId(): Long = id(sizes.frameId)

    fun location(): Location = Location(byte(), referenceTypeId(), methodId(), long())

    /** A value preceded by its type tag. */
    fun taggedValue(): Value = untaggedValue(byte())

    /** A value whose type tag is already known (array regions of primitives, typed slots). */
    fun untaggedValue(tag: Int): Value = when (tag.toChar()) {
        'Z' -> Value.Bool(boolean())
        'B' -> Value.Primitive(tag, byte().toByte().toLong())
        'C' -> Value.Char(short().toChar())
        'S' -> Value.Primitive(tag, short().toShort().toLong())
        'I' -> Value.Primitive(tag, int().toLong())
        'J' -> Value.Primitive(tag, long())
        'F' -> Value.Float(java.lang.Float.intBitsToFloat(int()))
        'D' -> Value.Double(java.lang.Double.longBitsToDouble(long()))
        'V' -> Value.Void
        else -> objectId().let { if (it == 0L) Value.Null else Value.Object(tag, it) }
    }

    private fun id(size: Int): Long {
        var v = 0L
        repeat(size) { v = (v shl 8) or byte().toLong() }
        return v
    }
}

/** A code position: a method's bytecode index in a class. [typeTag] is the class's [TypeTag]. */
data class Location(val typeTag: Int, val classId: Long, val methodId: Long, val codeIndex: Long)

/** A value as JDWP carries it. Object-like values keep their tag (`s` string, `[` array, `L` object, ...). */
sealed class Value {
    object Null : Value()
    object Void : Value()
    data class Bool(val value: Boolean) : Value()
    data class Char(val value: kotlin.Char) : Value()
    data class Float(val value: kotlin.Float) : Value()
    data class Double(val value: kotlin.Double) : Value()
    /** byte, short, int or long, by [tag]. */
    data class Primitive(val tag: Int, val value: Long) : Value()
    data class Object(val tag: Int, val id: Long) : Value() {
        val isString: Boolean get() = tag == Tag.STRING
        val isArray: Boolean get() = tag == Tag.ARRAY
    }
}

/** JDWP value tags (the first byte of a tagged value). */
object Tag {
    const val ARRAY = '['.code
    const val OBJECT = 'L'.code
    const val STRING = 's'.code
    const val THREAD = 't'.code
    const val CLASS_OBJECT = 'c'.code
}

/** The kind of reference type a [Location] or class ID names. */
object TypeTag {
    const val CLASS = 1
    const val INTERFACE = 2
    const val ARRAY = 3
}

/** Raised for a reply carrying a JDWP error code (see the JDWP spec's Error constants). */
class JdwpException(val errorCode: Int, command: String) : RuntimeException("JDWP error $errorCode for $command")
