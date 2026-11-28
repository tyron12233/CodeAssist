package dev.ide.preview.realview.hook

import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

/**
 * What aapt2 knows about an attribute when it compiles a literal: the formats it accepts (so `"123"` stays a string
 * for `android:text` but becomes an integer for `android:max`) and its enum/flag names. The runtime resource table
 * does not expose these, so they come from `attrs.xml` sources.
 */
class AttrTable(private val byName: Map<String, Attr>) {

    class Attr(val formats: Int, val enums: Map<String, Int>, val flags: Map<String, Int>) {
        fun accepts(format: Int) = formats == 0 || formats and format != 0
    }

    /** [key] is `package:name`, e.g. `android:orientation` or `com.example:layout_constraintTop_toTopOf`. */
    operator fun get(key: String): Attr? = byName[key]

    /** Both tables; an attribute in both merges (a bare re-declaration, as inside a styleable, adds nothing). */
    operator fun plus(other: AttrTable): AttrTable {
        if (other.byName.isEmpty()) return this
        if (byName.isEmpty()) return other
        val out = HashMap(byName)
        for ((k, v) in other.byName) {
            val old = out[k]
            out[k] = if (old == null) v else Attr(old.formats or v.formats, old.enums + v.enums, old.flags + v.flags)
        }
        return AttrTable(out)
    }

    val size: Int get() = byName.size

    /** One line per attribute, `key<TAB>formats<TAB>enum=v,…<TAB>flag=v,…`: the on-disk cache form ([read]). */
    fun write(out: java.io.Writer) {
        for ((k, a) in byName) {
            out.write(k); out.write("\t"); out.write(a.formats.toString()); out.write("\t")
            out.write(a.enums.entries.joinToString(",") { "${it.key}=${it.value}" }); out.write("\t")
            out.write(a.flags.entries.joinToString(",") { "${it.key}=${it.value}" }); out.write("\n")
        }
    }

    companion object {
        /** The table [write] wrote. */
        fun read(input: java.io.Reader): AttrTable {
            val map = HashMap<String, Attr>()
            fun pairs(s: String) = if (s.isEmpty()) emptyMap() else s.split(',').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
            input.buffered().forEachLine { line ->
                val f = line.split('\t')
                if (f.size == 4) map[f[0]] = Attr(f[1].toInt(), pairs(f[2]), pairs(f[3]))
            }
            return AttrTable(map)
        }

        const val REFERENCE = 1
        const val STRING = 2
        const val INTEGER = 4
        const val BOOLEAN = 8
        const val COLOR = 16
        const val FLOAT = 32
        const val DIMENSION = 64
        const val FRACTION = 128
        const val ENUM = 1 shl 16
        const val FLAGS = 1 shl 17

        val EMPTY = AttrTable(emptyMap())

        private fun format(token: String): Int = when (token.trim()) {
            "reference" -> REFERENCE
            "string" -> STRING
            "integer" -> INTEGER
            "boolean" -> BOOLEAN
            "color" -> COLOR
            "float" -> FLOAT
            "dimension" -> DIMENSION
            "fraction" -> FRACTION
            "enum" -> ENUM
            "flags" -> FLAGS
            else -> 0
        }

        private fun number(s: String): Int? = s.trim().let {
            if (it.startsWith("0x") || it.startsWith("0X")) it.substring(2).toLongOrNull(16)?.toInt() else it.toLongOrNull()?.toInt()
        }

        /**
         * Reads every `<attr>` of an `attrs.xml`-shaped values file (top level or inside `<declare-styleable>`) as
         * attributes of [pkg]. An attr declared twice (once with its format, once bare inside a styleable) merges.
         */
        fun parse(input: InputStream, pkg: String, into: MutableMap<String, Attr> = HashMap()): AttrTable {
            val p = android.util.Xml.newPullParser()
            p.setInput(input, null)
            var name: String? = null
            var formats = 0
            var enums = HashMap<String, Int>()
            var flags = HashMap<String, Int>()
            fun flush() {
                val n = name ?: return
                val key = "$pkg:$n"
                val old = into[key]
                if (old == null || formats != 0 || enums.isNotEmpty() || flags.isNotEmpty()) {
                    into[key] = Attr(
                        formats or (old?.formats ?: 0),
                        (old?.enums ?: emptyMap()) + enums,
                        (old?.flags ?: emptyMap()) + flags,
                    )
                }
                name = null
            }
            while (true) {
                when (p.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> when (p.name) {
                        "attr" -> {
                            flush()
                            name = p.getAttributeValue(null, "name")?.removePrefix("android:")
                                ?.takeIf { p.getAttributeValue(null, "name")?.startsWith("android:") != true || pkg == "android" }
                            formats = (p.getAttributeValue(null, "format") ?: "").split('|').fold(0) { a, t -> a or format(t) }
                            enums = HashMap(); flags = HashMap()
                        }
                        "enum" -> if (name != null) {
                            number(p.getAttributeValue(null, "value") ?: "")?.let { enums[p.getAttributeValue(null, "name")] = it }
                            formats = formats or ENUM
                        }
                        "flag" -> if (name != null) {
                            number(p.getAttributeValue(null, "value") ?: "")?.let { flags[p.getAttributeValue(null, "name")] = it }
                            formats = formats or FLAGS
                        }
                    }
                    XmlPullParser.END_TAG -> if (p.name == "attr") flush()
                }
            }
            flush()
            return AttrTable(into)
        }
    }
}
