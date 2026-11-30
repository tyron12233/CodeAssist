package dev.ide.lang.jdt.env

import org.eclipse.jdt.internal.compiler.env.ICompilationUnit
import org.eclipse.jdt.internal.compiler.lookup.LookupEnvironment
import org.eclipse.jdt.internal.compiler.lookup.ModuleBinding

/** A JDT compiler source unit over in-memory or on-disk content, identified by its FQCN. */
class JdtSourceUnit(fqcn: String, private val contents: CharArray) : ICompilationUnit {
    private val pkg = fqcn.substringBeforeLast('.', "")
    private val mainType = fqcn.substringAfterLast('.')
    private val fileNameChars = (fqcn.replace('.', '/') + ".java").toCharArray()

    override fun getContents(): CharArray = contents
    override fun getMainTypeName(): CharArray = mainType.toCharArray()
    override fun getPackageName(): Array<CharArray> =
        if (pkg.isEmpty()) emptyArray() else pkg.split('.').map { it.toCharArray() }.toTypedArray()
    override fun getFileName(): CharArray = fileNameChars
    override fun ignoreOptionalProblems(): Boolean = false

    // JDT 3.44's default returns null unless the name environment is module-aware, which ours is not,
    // and ecj then throws while reporting the missing module. These units are in the unnamed module.
    override fun module(environment: LookupEnvironment): ModuleBinding = environment.getModule(null)
}
