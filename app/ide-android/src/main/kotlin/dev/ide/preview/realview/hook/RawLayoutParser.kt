package dev.ide.preview.realview.hook

import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.util.TypedValue
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.Reader
import java.io.StringReader

/**
 * A layout's XML TEXT, served to `LayoutInflater.inflate(XmlPullParser, …)` as both the pull parser and the
 * `AttributeSet` every view constructor receives. No aapt2: names resolve through the linked table at read time,
 * literals are typed on demand ([ValueEncoder]), and the hooked `obtainStyledAttributes` ([RawResourceHooks])
 * recognises this class and resolves styles itself ([RawStyler]).
 *
 * `tools:` attributes are hidden, as aapt2 strips them.
 */
class RawLayoutParser(
    private val xml: String,
    private val res: Resources,
    private val appPackage: String,
    attrTable: AttrTable,
    /** Shared with [fresh] copies, so a retried inflation reports into the same set. */
    val missing: MutableSet<String> = LinkedHashSet(),
) : XmlResourceParser {

    /** Set by a caller that has started inflating from this parser (it is a one-pass stream). */
    var consumed = false

    /** A new parser over the same text, for a second inflation attempt. */
    fun fresh(): RawLayoutParser = RawLayoutParser(xml, res, appPackage, attrs, missing).also { it.consumed = true }

    internal val encoder = ValueEncoder(res, appPackage, attrTable)
    internal val attrs = attrTable
    internal val styler = RawStyler(res, this)

    private val p: XmlPullParser = Xml.newPullParser().apply { setInput(StringReader(xml)) }

    /** Indices of the delegate's attributes this element exposes (all but `tools:`), rebuilt per start tag. */
    private var visible = IntArray(0)
    private var visibleFor = -1
    private var event = 0

    /** Every string literal of the document, as the string pool [TypedArray]s read them from (built once). */
    internal val literals: LiteralPool = LiteralPool.scan(xml)

    /** Per start tag: each visible attribute's attr id and encoded value, computed once (views ask many times). */
    private var nameRes = IntArray(0)
    private var values = arrayOfNulls<Encoded>(0)

    private fun v(): IntArray {
        if (visibleFor != event) {
            visibleFor = event
            visible = if (p.eventType != XmlPullParser.START_TAG) IntArray(0) else
                (0 until p.attributeCount).filter { p.getAttributeNamespace(it) != ValueEncoder.TOOLS_NS }.toIntArray()
            nameRes = IntArray(visible.size) { -1 }
            values = arrayOfNulls(visible.size)
        }
        return visible
    }

    private fun idx(namespace: String?, name: String): Int {
        val vis = v()
        for (i in vis.indices) {
            val ns = p.getAttributeNamespace(vis[i])
            if (p.getAttributeName(vis[i]) == name && (namespace == null || ns == namespace) && (namespace != null || ns.isNullOrEmpty())) return i
        }
        return -1
    }

    // ------------------------------------------------------------------ typed reads (AttributeSet)

    internal fun attrKey(index: Int): String? {
        val pkg = encoder.attrPackage(getAttributeNamespace(index)) ?: return null
        return "$pkg:${getAttributeName(index)}"
    }

    internal fun encoded(index: Int): Encoded {
        v()
        values[index]?.let { return it }
        val e = encoder.encode(getAttributeValue(index), attrKey(index)?.let { attrs[it] })
        if (e is Encoded.Missing) missing += "${e.raw} @ ${p.positionDescription}"
        values[index] = e
        return e
    }

    private fun typedInt(index: Int, def: Int): Int = when (val e = encoded(index)) {
        is Encoded.Literal -> if (e.type in TypedValue.TYPE_FIRST_INT..TypedValue.TYPE_LAST_INT) e.data else def
        is Encoded.Ref -> e.id
        is Encoded.AttrRef -> e.id
        else -> def
    }

    override fun getAttributeNameResource(index: Int): Int {
        v()
        if (nameRes[index] < 0) nameRes[index] = encoder.attrId(getAttributeNamespace(index), getAttributeName(index))
        return nameRes[index]
    }

    override fun getAttributeListValue(index: Int, options: Array<out String>, defaultValue: Int): Int =
        options.indexOf(getAttributeValue(index)).takeIf { it >= 0 } ?: defaultValue

    override fun getAttributeBooleanValue(index: Int, defaultValue: Boolean): Boolean =
        (encoded(index) as? Encoded.Literal)?.takeIf { it.type in TypedValue.TYPE_FIRST_INT..TypedValue.TYPE_LAST_INT }
            ?.let { it.data != 0 } ?: defaultValue

    override fun getAttributeResourceValue(index: Int, defaultValue: Int): Int =
        (encoded(index) as? Encoded.Ref)?.id ?: defaultValue

    override fun getAttributeIntValue(index: Int, defaultValue: Int): Int = typedInt(index, defaultValue)
    override fun getAttributeUnsignedIntValue(index: Int, defaultValue: Int): Int = typedInt(index, defaultValue)

    override fun getAttributeFloatValue(index: Int, defaultValue: Float): Float =
        (encoded(index) as? Encoded.Literal)?.takeIf { it.type == TypedValue.TYPE_FLOAT }
            ?.let { java.lang.Float.intBitsToFloat(it.data) } ?: getAttributeValue(index).toFloatOrNull() ?: defaultValue

    override fun getAttributeListValue(namespace: String?, attribute: String, options: Array<out String>, defaultValue: Int): Int =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeListValue(it, options, defaultValue) }

    override fun getAttributeBooleanValue(namespace: String?, attribute: String, defaultValue: Boolean): Boolean =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeBooleanValue(it, defaultValue) }

    override fun getAttributeResourceValue(namespace: String?, attribute: String, defaultValue: Int): Int =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeResourceValue(it, defaultValue) }

    override fun getAttributeIntValue(namespace: String?, attribute: String, defaultValue: Int): Int =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeIntValue(it, defaultValue) }

    override fun getAttributeUnsignedIntValue(namespace: String?, attribute: String, defaultValue: Int): Int =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeUnsignedIntValue(it, defaultValue) }

    override fun getAttributeFloatValue(namespace: String?, attribute: String, defaultValue: Float): Float =
        idx(namespace, attribute).let { if (it < 0) defaultValue else getAttributeFloatValue(it, defaultValue) }

    override fun getIdAttribute(): String? = getAttributeValue(ValueEncoder.ANDROID_NS, "id")
    override fun getClassAttribute(): String? = getAttributeValue(null, "class")

    /** As `XmlBlock.Parser`, which looks `id` up WITHOUT a namespace (so `android:id` gives [defaultValue]). */
    override fun getIdAttributeResourceValue(defaultValue: Int): Int =
        getAttributeResourceValue(null, "id", defaultValue)

    /** `style="@style/X"` as its id; `style="?attr/x"` as the attribute's id, as a compiled parser reports it. */
    override fun getStyleAttribute(): Int {
        val i = idx(null, "style")
        if (i < 0) return 0
        return when (val e = encoded(i)) {
            is Encoded.Ref -> e.id
            is Encoded.AttrRef -> e.id
            else -> 0
        }
    }

    internal fun styleIsAttr(): Boolean {
        val i = idx(null, "style")
        return i >= 0 && getAttributeValue(i).trim().startsWith("?")
    }

    // ------------------------------------------------------------------ attributes (shared by both interfaces)

    override fun getAttributeCount(): Int = if (p.eventType == XmlPullParser.START_TAG) v().size else -1
    override fun getAttributeNamespace(index: Int): String = p.getAttributeNamespace(v()[index])
    override fun getAttributeName(index: Int): String = p.getAttributeName(v()[index])
    override fun getAttributePrefix(index: Int): String? = p.getAttributePrefix(v()[index])
    override fun getAttributeType(index: Int): String = p.getAttributeType(v()[index])
    override fun isAttributeDefault(index: Int): Boolean = p.isAttributeDefault(v()[index])
    override fun getAttributeValue(index: Int): String = p.getAttributeValue(v()[index])
    override fun getAttributeValue(namespace: String?, name: String): String? =
        idx(namespace, name).let { if (it < 0) null else getAttributeValue(it) }

    // ------------------------------------------------------------------ the pull parser

    override fun next(): Int = p.next().also { moved(it) }
    override fun nextToken(): Int = p.nextToken().also { moved(it) }
    override fun nextTag(): Int = p.nextTag().also { moved(it) }
    override fun nextText(): String = p.nextText().also { moved(p.eventType) }

    /** How many start tags the stream has passed: the current one's line is [LiteralPool.startLines]`[starts - 1]`. */
    private var starts = 0
    private fun moved(type: Int) { event++; if (type == XmlPullParser.START_TAG) starts++ }
    override fun require(type: Int, namespace: String?, name: String?) = p.require(type, namespace, name)
    override fun getEventType(): Int = p.eventType
    override fun setFeature(name: String, state: Boolean) = p.setFeature(name, state)
    override fun getFeature(name: String): Boolean = p.getFeature(name)
    override fun setProperty(name: String, value: Any?) = p.setProperty(name, value)
    override fun getProperty(name: String): Any? = p.getProperty(name)
    override fun setInput(`in`: Reader?) = throw UnsupportedOperationException()
    override fun setInput(inputStream: InputStream?, inputEncoding: String?) = throw UnsupportedOperationException()
    override fun getInputEncoding(): String? = p.inputEncoding
    override fun defineEntityReplacementText(entityName: String, replacementText: String) =
        p.defineEntityReplacementText(entityName, replacementText)
    override fun getNamespaceCount(depth: Int): Int = p.getNamespaceCount(depth)
    override fun getNamespacePrefix(pos: Int): String? = p.getNamespacePrefix(pos)
    override fun getNamespaceUri(pos: Int): String = p.getNamespaceUri(pos)
    override fun getNamespace(prefix: String?): String? = p.getNamespace(prefix)
    override fun getNamespace(): String = p.namespace
    override fun getDepth(): Int = p.depth
    /** As `XmlBlock.Parser` words it, so an error a view throws reads the same as from the compiled layout. */
    override fun getPositionDescription(): String = "Binary XML file line #$lineNumber"

    /** A start tag's line is where the tag OPENS, as aapt2 records it (the pull parser is past its `>`). */
    override fun getLineNumber(): Int =
        if (p.eventType == XmlPullParser.START_TAG) literals.startLines.getOrElse(starts - 1) { p.lineNumber } else p.lineNumber
    override fun getColumnNumber(): Int = p.columnNumber
    override fun isWhitespace(): Boolean = p.isWhitespace
    override fun getText(): String? = p.text
    override fun getTextCharacters(holderForStartAndLength: IntArray): CharArray? = p.getTextCharacters(holderForStartAndLength)
    override fun getName(): String? = p.name
    override fun getPrefix(): String? = p.prefix
    override fun isEmptyElementTag(): Boolean = p.isEmptyElementTag
    override fun close() {}
}
