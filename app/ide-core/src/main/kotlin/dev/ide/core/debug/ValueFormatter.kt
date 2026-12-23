package dev.ide.core.debug

import dev.ide.build.DebugVariable
import dev.ide.debug.jdwp.JdwpVm
import dev.ide.debug.jdwp.Value

/**
 * How the debugger shows a value: primitives and strings as their text, a boxed number or character as the value
 * it holds, an array as its type and length and an object as its type, both expandable into their elements or
 * fields.
 */
internal class ValueFormatter(private val vm: JdwpVm) {

    /** [name] holding [value], whose declared type is [signature] when known (a local's, a field's). */
    fun variable(name: String, value: Value, signature: String? = null): DebugVariable = when (value) {
        Value.Null -> DebugVariable(name, signature?.let(::typeName) ?: "", "null")
        Value.Void -> DebugVariable(name, "void", "")
        is Value.Bool -> DebugVariable(name, "boolean", value.value.toString())
        is Value.Char -> DebugVariable(name, "char", "'${value.value}'")
        is Value.Float -> DebugVariable(name, "float", value.value.toString())
        is Value.Double -> DebugVariable(name, "double", value.value.toString())
        is Value.Primitive -> DebugVariable(name, typeName(value.tag.toChar().toString()), value.value.toString())
        is Value.Object -> objectVariable(name, value)
    }

    private fun objectVariable(name: String, value: Value.Object): DebugVariable {
        if (value.isString) {
            val text = runCatching { vm.stringValue(value.id) }.getOrDefault("?")
            return DebugVariable(name, "String", quote(text))
        }
        val type = runCatching { vm.typeOf(value.id) }.getOrNull()
        val signature = type?.signature ?: "Ljava/lang/Object;"
        if (signature.startsWith("[")) {
            val length = runCatching { vm.arrayLength(value.id) }.getOrDefault(0)
            val element = typeName(signature.substring(1))
            return DebugVariable(name, "$element[]", "$element[$length]", value.id.takeIf { length > 0 })
        }
        val simple = typeName(signature)
        BOXES[signature]?.let { _ ->
            val field = runCatching { vm.fields(type!!.id).firstOrNull { it.name == "value" && !it.isStatic } }.getOrNull()
            val inner = field?.let { f -> runCatching { vm.fieldValues(value.id, listOf(f.id)).single() }.getOrNull() }
            if (inner != null) return variable(name, inner).copy(type = simple)
        }
        return DebugVariable(name, simple, "$simple@${value.id}", value.id)
    }

    /** The fields of the object [ref], or the elements of the array [ref] (the first [MAX_ELEMENTS]). */
    fun children(ref: Long): List<DebugVariable> {
        val type = vm.typeOf(ref)
        if (type.signature.startsWith("[")) {
            val length = vm.arrayLength(ref)
            val count = minOf(length, MAX_ELEMENTS)
            if (count == 0) return emptyList()
            val element = type.signature.substring(1)
            return vm.arrayValues(ref, 0, count).mapIndexed { i, v -> variable("[$i]", v, element) }
        }
        val out = ArrayList<DebugVariable>()
        var current: Long? = type.id
        while (current != null) {
            val fields = vm.fields(current).filter { !it.isStatic }
            if (fields.isNotEmpty()) {
                vm.fieldValues(ref, fields.map { it.id }).zip(fields).forEach { (v, f) -> out += variable(f.name, v, f.signature) }
            }
            current = runCatching { vm.superclass(current!!) }.getOrNull()
                ?.takeIf { vm.signature(it) != "Ljava/lang/Object;" }
        }
        return out
    }

    /** An exception's type and message, for the pause that it caused. */
    fun exceptionText(id: Long): String {
        val type = runCatching { typeName(vm.typeOf(id).signature) }.getOrDefault("Throwable")
        val message = runCatching {
            val fields = generateSequence(vm.typeOf(id).id) { vm.superclass(it) }
                .flatMap { vm.fields(it).asSequence() }
                .firstOrNull { it.name == "detailMessage" }
            val v = fields?.let { vm.fieldValues(id, listOf(it.id)).single() }
            (v as? Value.Object)?.takeIf { it.isString }?.let { vm.stringValue(it.id) }
        }.getOrNull()
        return if (message != null) "$type: $message" else type
    }

    private fun quote(text: String): String {
        val shown = if (text.length > MAX_STRING) text.take(MAX_STRING) + "…" else text
        return "\"" + shown.replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"") + "\""
    }

    companion object {
        const val MAX_ELEMENTS = 100
        const val MAX_STRING = 200

        private val BOXES = setOf(
            "Ljava/lang/Integer;", "Ljava/lang/Long;", "Ljava/lang/Short;", "Ljava/lang/Byte;",
            "Ljava/lang/Character;", "Ljava/lang/Boolean;", "Ljava/lang/Float;", "Ljava/lang/Double;",
        ).associateWith { it }

        /** A type signature as source shows it: `I` is int, `Ljava/lang/String;` String, `[I` int[]. */
        fun typeName(signature: String): String = when {
            signature.startsWith("[") -> typeName(signature.substring(1)) + "[]"
            signature.startsWith("L") -> signature.removePrefix("L").removeSuffix(";").substringAfterLast('/').substringAfterLast('$')
            else -> when (signature.firstOrNull()) {
                'Z' -> "boolean"; 'B' -> "byte"; 'C' -> "char"; 'S' -> "short"; 'I' -> "int"
                'J' -> "long"; 'F' -> "float"; 'D' -> "double"; 'V' -> "void"; else -> signature
            }
        }
    }
}
