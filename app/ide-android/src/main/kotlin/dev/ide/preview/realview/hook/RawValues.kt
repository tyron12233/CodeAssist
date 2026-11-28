package dev.ide.preview.realview.hook

import android.content.res.Resources
import android.util.TypedValue

/**
 * An attribute value as aapt2 would have compiled it from its XML text: a typed literal, a string, a reference
 * (`@type/name`, `?attr/name`), `@null`/`@empty`, or a reference whose resource is not in the linked table.
 */
internal sealed interface Encoded {
    /** A typed literal: [type] is a [TypedValue] `TYPE_*` and [data] its payload. */
    data class Literal(val type: Int, val data: Int) : Encoded
    /** A string literal: [text] after aapt2's escape processing. */
    data class Str(val text: String) : Encoded
    /** `@[+][pkg:]type/name` resolved to [id]. */
    data class Ref(val id: Int) : Encoded
    /** `?[pkg:][attr/]name` resolved to the attribute [id]. */
    data class AttrRef(val id: Int) : Encoded
    /** `@null` (undefined, which still hides every lower layer) or `@empty`. */
    data class Null(val empty: Boolean) : Encoded
    /** A reference to a resource the linked table does not have (yet): source-only, or a typo. */
    data class Missing(val raw: String) : Encoded
}

/**
 * Parses attribute text the way aapt2's `ResourceUtils::TryParseItemForAttribute` does: null/empty, references, then
 * the formats the attribute accepts (color, boolean, integer, float/dimension/fraction), then enum and flag names,
 * and a string when nothing else applies. Resource names go through the runtime table ([Resources.getIdentifier]).
 */
internal class ValueEncoder(
    private val res: Resources,
    /** The package `@string/x` (no package) refers to: the project's. */
    private val appPackage: String,
    private val attrs: AttrTable,
) {
    /** Ids handed to `@+id/` names the linked table has no entry for, stable for this encoder's life. */
    private val spareIds = HashMap<String, Int>()
    private var nextSpare = 0x7f7e0000

    /** `Resources.getIdentifier` is a by-name table search; a layout asks for the same few names over and over. */
    private val ids = HashMap<String, Int>()
    private fun identifier(name: String, type: String, pkg: String): Int =
        ids.getOrPut("$type/$pkg:$name") { res.getIdentifier(name, type, pkg) }

    fun encode(raw: String, attr: AttrTable.Attr?): Encoded {
        val s = raw.trim()
        when (s) {
            "@null" -> return Encoded.Null(empty = false)
            "@empty" -> return Encoded.Null(empty = true)
        }
        val formats = attr?.formats ?: 0
        val any = formats == 0
        // Sample data (`tools:text="@sample/users.json/name"` once the preview rewrite made it a real attribute):
        // aapt2 never links a `sample` reference; it keeps the text as a string, and rejects it where no string fits.
        if (SAMPLE.matches(s)) return if (any || formats and AttrTable.STRING != 0) Encoded.Str(unescape(raw)) else Encoded.Missing(s)
        if (s.startsWith("@") && s.length > 1 && s[1] != '@') reference(s)?.let { return it }
        if (s.startsWith("?") && s.length > 1) attrReference(s)?.let { return it }
        if ((any || formats and AttrTable.COLOR != 0) && s.startsWith("#")) color(s)?.let { return it }
        if (any || formats and AttrTable.BOOLEAN != 0) {
            if (s == "true") return Encoded.Literal(TypedValue.TYPE_INT_BOOLEAN, -1)
            if (s == "false") return Encoded.Literal(TypedValue.TYPE_INT_BOOLEAN, 0)
        }
        if (formats and AttrTable.INTEGER != 0) integer(s)?.let { return it }
        if (any || formats and (AttrTable.FLOAT or AttrTable.DIMENSION or AttrTable.FRACTION) != 0) {
            floating(s, if (any) AttrTable.DIMENSION or AttrTable.FRACTION else formats)?.let { return it }
        }
        if (attr != null && formats and AttrTable.ENUM != 0) attr.enums[s]?.let { return Encoded.Literal(TypedValue.TYPE_INT_DEC, it) }
        if (attr != null && formats and AttrTable.FLAGS != 0) flags(s, attr)?.let { return it }
        return Encoded.Str(unescape(raw))
    }

    /** `@[+][*][pkg:]type/name`. */
    fun reference(s: String): Encoded? {
        var body = s.substring(1)
        val create = body.startsWith("+")
        if (create) body = body.substring(1)
        if (body.startsWith("*")) body = body.substring(1)
        val slash = body.indexOf('/')
        if (slash <= 0) return null
        var type = body.substring(0, slash)
        val name = body.substring(slash + 1)
        var pkg = appPackage
        val colon = type.indexOf(':')
        if (colon >= 0) {
            pkg = type.substring(0, colon)
            type = type.substring(colon + 1)
        }
        if (type == "tools" || pkg == "tools") return null
        val id = identifier(name, type, pkg)
        if (id != 0) return Encoded.Ref(id)
        if (type == "id") return Encoded.Ref(spareIds.getOrPut("$pkg:$name") { nextSpare++ })
        return Encoded.Missing(s)
    }

    /** `?[pkg:][attr/]name`. */
    fun attrReference(s: String): Encoded? {
        var body = s.substring(1)
        var pkg = appPackage
        val colon = body.indexOf(':')
        if (colon >= 0) {
            pkg = body.substring(0, colon)
            body = body.substring(colon + 1)
        }
        body = body.removePrefix("attr/")
        if (body.isEmpty() || body.contains('/')) return null
        val id = identifier(body, "attr", pkg)
        return if (id != 0) Encoded.AttrRef(id) else Encoded.Missing(s)
    }

    /** The attribute id an XML attribute name refers to, or 0 (no namespace, `tools:`, unknown). */
    fun attrId(namespace: String?, name: String): Int {
        val pkg = attrPackage(namespace) ?: return 0
        return identifier(name, "attr", pkg)
    }

    fun attrPackage(namespace: String?): String? = when {
        namespace.isNullOrEmpty() -> null
        namespace == ANDROID_NS -> "android"
        namespace == RES_AUTO_NS -> appPackage
        namespace.startsWith(RES_PREFIX) -> namespace.substring(RES_PREFIX.length)
        else -> null
    }

    private fun color(s: String): Encoded? {
        val hex = s.substring(1)
        if (hex.any { Character.digit(it, 16) < 0 }) return null
        fun d(i: Int) = Character.digit(hex[i], 16)
        return when (hex.length) {
            3 -> Encoded.Literal(TypedValue.TYPE_INT_COLOR_RGB4, (0xff shl 24) or (d(0) * 0x11 shl 16) or (d(1) * 0x11 shl 8) or d(2) * 0x11)
            4 -> Encoded.Literal(TypedValue.TYPE_INT_COLOR_ARGB4, (d(0) * 0x11 shl 24) or (d(1) * 0x11 shl 16) or (d(2) * 0x11 shl 8) or d(3) * 0x11)
            6 -> Encoded.Literal(TypedValue.TYPE_INT_COLOR_RGB8, (0xff shl 24) or hex.toLong(16).toInt())
            8 -> Encoded.Literal(TypedValue.TYPE_INT_COLOR_ARGB8, hex.toLong(16).toInt())
            else -> null
        }
    }

    private fun integer(s: String): Encoded? {
        if (s.startsWith("0x") || s.startsWith("0X")) {
            return s.substring(2).toLongOrNull(16)?.takeIf { it <= 0xffffffffL }?.let { Encoded.Literal(TypedValue.TYPE_INT_HEX, it.toInt()) }
        }
        return s.toLongOrNull()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.let { Encoded.Literal(TypedValue.TYPE_INT_DEC, it.toInt()) }
    }

    private fun floating(s: String, formats: Int): Encoded? {
        val m = FLOAT_RE.matchEntire(s) ?: return null
        val f = m.groupValues[1].toFloatOrNull() ?: return null
        val unit = m.groupValues[2]
        return when (unit) {
            "" -> if (formats and AttrTable.FLOAT != 0) Encoded.Literal(TypedValue.TYPE_FLOAT, java.lang.Float.floatToRawIntBits(f)) else null
            "%", "%p" -> if (formats and AttrTable.FRACTION != 0) {
                Encoded.Literal(TypedValue.TYPE_FRACTION, complex(f / 100f) or (if (unit == "%p") 1 else 0))
            } else null
            else -> {
                val u = UNITS[unit] ?: return null
                if (formats and AttrTable.DIMENSION != 0) Encoded.Literal(TypedValue.TYPE_DIMENSION, complex(f) or u) else null
            }
        }
    }

    private fun flags(s: String, attr: AttrTable.Attr): Encoded? {
        var v = 0
        for (part in s.split('|')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            v = v or (attr.flags[p] ?: return null)
        }
        return Encoded.Literal(TypedValue.TYPE_INT_HEX, v)
    }

    companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val RES_AUTO_NS = "http://schemas.android.com/apk/res-auto"
        const val TOOLS_NS = "http://schemas.android.com/tools"
        private const val RES_PREFIX = "http://schemas.android.com/apk/res/"
        private val SAMPLE = Regex("""@\+?\*?([\w.]+:)?sample/.+""")

        private val FLOAT_RE = Regex("""([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)\s*(px|dip|dp|sp|pt|in|mm|%p|%)?""")
        private val UNITS = mapOf(
            "px" to TypedValue.COMPLEX_UNIT_PX, "dip" to TypedValue.COMPLEX_UNIT_DIP, "dp" to TypedValue.COMPLEX_UNIT_DIP,
            "sp" to TypedValue.COMPLEX_UNIT_SP, "pt" to TypedValue.COMPLEX_UNIT_PT, "in" to TypedValue.COMPLEX_UNIT_IN,
            "mm" to TypedValue.COMPLEX_UNIT_MM,
        )

        /** libandroidfw's `floatToComplex`: the radix and 24-bit mantissa of a dimension or fraction (unit bits clear). */
        fun complex(value: Float): Int {
            var f = value
            val neg = f < 0
            if (neg) f = -f
            val bits = (f * (1 shl 23) + 0.5f).toLong()
            val radix: Int
            val shift: Int
            when {
                bits and 0x7fffffL == 0L -> { radix = TypedValue.COMPLEX_RADIX_23p0; shift = 23 }
                bits and -0x800000L == 0L -> { radix = TypedValue.COMPLEX_RADIX_0p23; shift = 0 }
                bits and -0x80000000L == 0L -> { radix = TypedValue.COMPLEX_RADIX_8p15; shift = 8 }
                bits and -0x8000000000L == 0L -> { radix = TypedValue.COMPLEX_RADIX_16p7; shift = 16 }
                else -> { radix = TypedValue.COMPLEX_RADIX_23p0; shift = 23 }
            }
            var mantissa = ((bits shr shift) and TypedValue.COMPLEX_MANTISSA_MASK.toLong()).toInt()
            if (neg) mantissa = -mantissa and TypedValue.COMPLEX_MANTISSA_MASK
            return (radix shl TypedValue.COMPLEX_RADIX_SHIFT) or (mantissa shl TypedValue.COMPLEX_MANTISSA_SHIFT)
        }

        /**
         * aapt2's string processing for an XML ATTRIBUTE value (`StringBuilder(preserve_spaces = true)`): backslash
         * escapes only. Whitespace is kept as written and double quotes are literal characters, unlike a string in
         * `values/` (checked against aapt2 2.20: `"a  b"`, `"  lead"` and `"\"q  x\" y"` compile unchanged).
         */
        fun unescape(raw: String): String {
            if (raw.indexOf('\\') < 0) return raw
            val out = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length) {
                    when (val n = raw[++i]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'u' -> if (i + 4 < raw.length) {
                            raw.substring(i + 1, i + 5).toIntOrNull(16)?.let { out.append(it.toChar()); i += 4 } ?: out.append('u')
                        } else out.append('u')
                        else -> out.append(n)
                    }
                } else out.append(c)
                i++
            }
            return out.toString()
        }
    }
}
