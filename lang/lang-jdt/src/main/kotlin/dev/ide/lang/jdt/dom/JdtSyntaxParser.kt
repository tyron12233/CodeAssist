package dev.ide.lang.jdt.dom

import dev.ide.lang.jdt.jdtStandaloneCompilerOptions
import dev.ide.vfs.VirtualFile
import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.dom.AST
import org.eclipse.jdt.core.dom.ASTParser
import org.eclipse.jdt.core.dom.CompilationUnit

/**
 * A syntax-only, error-tolerant JDT parse of one Java file: the recovering DOM tree with bindings off.
 *
 * No bindings means no classpath or sourcepath scan, so this needs nothing but the text. It is the tree
 * the Java block mapping is written against (its statement kinds are JDT's class names) and the tree the
 * "generate member" intentions read fields from. The editor's own Java backend is `:lang-java`; this is
 * not a second analyzer, only a parser for the two features whose logic is purely syntactic.
 */
object JdtSyntaxParser {

    fun parse(file: VirtualFile, text: CharSequence, documentVersion: Long = 0L): JdtParsedFile {
        val parser = ASTParser.newParser(AST.getJLSLatest())
        parser.setKind(ASTParser.K_COMPILATION_UNIT)
        parser.setCompilerOptions(HashMap(OPTIONS))
        parser.setResolveBindings(false)
        parser.setStatementsRecovery(true)
        parser.setSource(text.toString().toCharArray())
        val cu = parser.createAST(null) as CompilationUnit
        return JdtParsedFile(file, documentVersion, cu, text)
    }

    // The newest source level, so a construct the module's own level rejects still parses into a tree:
    // reporting it is the editor backend's job, not this parser's.
    private val OPTIONS: Map<String, String> = jdtStandaloneCompilerOptions(JavaCore.VERSION_21)
}
