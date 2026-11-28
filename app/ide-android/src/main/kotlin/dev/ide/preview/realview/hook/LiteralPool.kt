package dev.ide.preview.realview.hook

import android.content.res.XmlResourceParser
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The string literals of one raw layout, as a real binary-XML string pool, and its start tags' lines.
 *
 * A `TypedArray` reads a literal string (asset cookie -1) from `mXml.getPooledString(index)`, where `mXml` must be
 * an `XmlBlock.Parser`, and words an error about its element with `mXml.getPositionDescription()` ("Binary XML file
 * line #N"). So each document's literals go into a minimal binary XML (string pool + an empty root element holding
 * one empty element per line a start tag opens on) loaded through the hidden `XmlBlock(byte[])`, and the hooked
 * `obtainStyledAttributes` points the arrays it fills at a parser of that block standing on the element's line.
 * Nothing is inflated from it.
 */
internal class LiteralPool private constructor(
    private val strings: List<String>,
    /** The line each start tag of the document opens on, in document order. */
    val startLines: IntArray,
) {

    private val index = HashMap<String, Int>().apply { strings.forEachIndexed { i, s -> putIfAbsent(s, i) } }

    /** The pool index of [s]; strings the scan did not see are appended before the block is first built. */
    fun indexOf(s: String): Int = index[s] ?: synchronized(this) {
        index.getOrPut(s) { check(block == null) { "literal pool already built" }; extra += s; strings.size + extra.size - 1 }
    }

    private val extra = ArrayList<String>()
    private var block: Any? = null
    private val parsers = HashMap<Int, XmlResourceParser>()

    /** An `XmlBlock.Parser` over this pool standing on [line] (built on first use; any line works for strings). */
    fun parserAt(line: Int): XmlResourceParser = synchronized(this) {
        parsers.getOrPut(line) {
            val b = block ?: XML_BLOCK_CTOR.newInstance(encode(strings + extra + ROOT, lines())).also { block = it }
            val p = NEW_PARSER.invoke(b) as XmlResourceParser
            while (true) {
                val e = p.next()
                if (e == XmlPullParser.END_DOCUMENT || (e == XmlPullParser.START_TAG && p.lineNumber == line)) break
            }
            p
        }
    }

    private fun lines(): IntArray = startLines.distinct().sorted().toIntArray()

    companion object {
        private const val ROOT = "pool"

        private val XML_BLOCK = Class.forName("android.content.res.XmlBlock")
        private val XML_BLOCK_CTOR = XML_BLOCK.getDeclaredConstructor(ByteArray::class.java).apply { isAccessible = true }
        private val NEW_PARSER = XML_BLOCK.getDeclaredMethod("newParser").apply { isAccessible = true }

        /** Every attribute value of [xml], unescaped, so indices are known before any view asks. */
        fun scan(xml: String): LiteralPool {
            val seen = LinkedHashSet<String>()
            runCatching {
                val p = Xml.newPullParser()
                p.setInput(StringReader(xml))
                while (p.next() != XmlPullParser.END_DOCUMENT) {
                    if (p.eventType == XmlPullParser.START_TAG) {
                        for (i in 0 until p.attributeCount) seen += ValueEncoder.unescape(p.getAttributeValue(i))
                    }
                }
            }
            return LiteralPool(seen.toList(), startLines(xml))
        }

        /**
         * The 1-based line each start tag of [xml] opens on, in document order (what aapt2 records; a pull parser
         * reports the line of the tag's `>`). Comments, CDATA, processing instructions, declarations and quoted
         * attribute values are skipped.
         */
        internal fun startLines(xml: String): IntArray {
            val out = ArrayList<Int>()
            var line = 1
            var i = 0
            fun skipTo(end: String) {
                val j = xml.indexOf(end, i).let { if (it < 0) xml.length else it + end.length }
                while (i < j) { if (xml[i] == '\n') line++; i++ }
            }
            while (i < xml.length) {
                val c = xml[i]
                when {
                    c == '\n' -> { line++; i++ }
                    c != '<' -> i++
                    xml.startsWith("<!--", i) -> skipTo("-->")
                    xml.startsWith("<![CDATA[", i) -> skipTo("]]>")
                    xml.startsWith("<?", i) -> skipTo("?>")
                    xml.startsWith("<!", i) || xml.startsWith("</", i) -> skipTo(">")
                    else -> {
                        out += line
                        i++
                        var quote = 0.toChar()
                        while (i < xml.length) {
                            val d = xml[i]
                            if (d == '\n') line++
                            i++
                            if (quote != 0.toChar()) { if (d == quote) quote = 0.toChar() }
                            else if (d == '"' || d == '\'') quote = d
                            else if (d == '>') break
                        }
                    }
                }
            }
            return out.toIntArray()
        }

        /**
         * `RES_XML_TYPE` { UTF-16 string pool, `<pool>` { an empty `<pool>` at each of [lines] } }. The element name
         * is the last string.
         */
        internal fun encode(strings: List<String>, lines: IntArray = IntArray(0)): ByteArray {
            val data = ArrayList<ByteArray>()
            var dataLen = 0
            for (s in strings) {
                val n = s.length
                val len = if (n > 0x7fff) 4 else 2
                val b = ByteBuffer.allocate(len + n * 2 + 2).order(ByteOrder.LITTLE_ENDIAN)
                if (n > 0x7fff) {
                    b.putShort(((n shr 16) or 0x8000).toShort()); b.putShort((n and 0xffff).toShort())
                } else b.putShort(n.toShort())
                for (c in s) b.putChar(c)
                b.putShort(0)
                data += b.array(); dataLen += b.capacity()
            }
            val pad = (4 - dataLen % 4) % 4
            val poolHeader = 28
            val stringsStart = poolHeader + 4 * strings.size
            val poolSize = stringsStart + dataLen + pad
            val elementSize = 16 + 20
            val endSize = 16 + 8
            val total = 8 + poolSize + (elementSize + endSize) * (1 + lines.size)
            val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            // ResXMLTree_header
            out.putShort(0x0003).putShort(8).putInt(total)
            // ResStringPool_header
            out.putShort(0x0001).putShort(poolHeader.toShort()).putInt(poolSize)
            out.putInt(strings.size).putInt(0).putInt(0).putInt(stringsStart).putInt(0)
            var off = 0
            for (d in data) { out.putInt(off); off += d.size }
            for (d in data) out.put(d)
            repeat(pad) { out.put(0) }
            val name = strings.size - 1
            // RES_XML_START_ELEMENT_TYPE: ResXMLTree_node (line) + ResXMLTree_attrExt (no attributes)
            fun start(line: Int) {
                out.putShort(0x0102).putShort(16).putInt(elementSize).putInt(line).putInt(-1)
                out.putInt(-1).putInt(name).putShort(20).putShort(20).putShort(0).putShort(0).putShort(0).putShort(0)
            }
            // RES_XML_END_ELEMENT_TYPE: ResXMLTree_node + ResXMLTree_endElementExt
            fun end(line: Int) {
                out.putShort(0x0103).putShort(16).putInt(endSize).putInt(line).putInt(-1)
                out.putInt(-1).putInt(name)
            }
            start(0)
            for (l in lines) { start(l); end(l) }
            end(0)
            return out.array()
        }
    }
}
