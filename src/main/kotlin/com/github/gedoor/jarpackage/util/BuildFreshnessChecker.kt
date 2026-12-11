package com.github.gedoor.jarpackage.util

import com.intellij.openapi.module.Module
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.Opcodes

/**
 * 检测编译产物（.class）是否落后于源码。
 *
 * 增量编译偶尔会漏编译被修改的源码，此时磁盘上的 .class 仍是旧版本，
 * 直接打包会把旧代码打进 jar。这里通过对比源码和对应 class 文件的
 * 修改时间来判断编译产物是否新鲜。
 */
object BuildFreshnessChecker {

    data class StaleClass(val source: VirtualFile, val clazz: VirtualFile)

    /**
     * 计算模块的编译输出目录，并强制同步刷新 VFS，保证随后读到的是磁盘上的最新内容。
     * 返回 java 编译目录，以及（如果存在）kotlin 编译目录。
     */
    @JvmStatic
    fun resolveOutputRoots(module: Module): List<VirtualFile> {
        val javaRoot = CompilerModuleExtension.getInstance(module)?.compilerOutputPath ?: return emptyList()
        val classesDir = javaRoot.parent?.parent
        if (classesDir != null) {
            // async=false 同步刷新，force=true 即使时间戳/大小没变也重新加载
            VfsUtil.markDirtyAndRefresh(false, true, true, classesDir)
        }
        val roots = mutableListOf(javaRoot)
        val kotlinRoot = classesDir?.findChild("kotlin")?.findChild(javaRoot.name)
        if (kotlinRoot != null && kotlinRoot.exists()) {
            roots.add(kotlinRoot)
        }
        return roots
    }

    /**
     * 找出编译产物比源码旧的条目。class 文件通过字节码里的 SourceFile 属性
     * 反查它对应的源码文件，再按包路径匹配后比较修改时间。
     */
    @JvmStatic
    fun findStale(module: Module, outputRoots: List<VirtualFile>): List<StaleClass> {
        val sourceRoots = ModuleRootManager.getInstance(module).getSourceRoots(false).toList()
        val sourcesByName = HashMap<String, MutableList<VirtualFile>>()
        for (root in sourceRoots) {
            visitSources(root) { file ->
                sourcesByName.getOrPut(file.name) { mutableListOf() }.add(file)
            }
        }
        if (sourcesByName.isEmpty()) return emptyList()

        // 所有源码中最新的修改时间；class 不早于它就不可能过期，可跳过解析
        val newestSourceTime = sourcesByName.values.maxOf { files -> files.maxOf { it.timeStamp } }

        val stale = mutableListOf<StaleClass>()
        for (root in outputRoots) {
            visitClassFiles(root) { clazz ->
                if (clazz.timeStamp >= newestSourceTime) return@visitClassFiles
                val sourceName = readSourceFileName(clazz) ?: return@visitClassFiles
                val candidates = sourcesByName[sourceName] ?: return@visitClassFiles
                val relativePath = VfsUtil.getRelativePath(clazz, root) ?: return@visitClassFiles
                val classPackagePath = relativePath.substringBeforeLast('/', "")
                // 同一个文件名可能出现在不同包，取包路径匹配中时间最新的那个源码才比较
                val source = candidates
                    .filter { source ->
                        val sourceRelative = sourceRoots.firstNotNullOfOrNull { VfsUtil.getRelativePath(source, it) }
                        sourceRelative?.substringBeforeLast('/', "") == classPackagePath
                    }
                    .maxByOrNull { it.timeStamp }
                    ?: return@visitClassFiles
                if (clazz.timeStamp < source.timeStamp) {
                    stale.add(StaleClass(source, clazz))
                }
            }
        }
        return stale
    }

    private fun visitSources(dir: VirtualFile, visit: (VirtualFile) -> Unit) {
        for (child in dir.children) {
            if (child.isDirectory) {
                visitSources(child, visit)
            } else if (child.name.endsWith(".java") || child.name.endsWith(".kt")) {
                visit(child)
            }
        }
    }

    private fun visitClassFiles(dir: VirtualFile, visit: (VirtualFile) -> Unit) {
        for (child in dir.children) {
            if (child.isDirectory) {
                visitClassFiles(child, visit)
            } else if (child.extension == "class") {
                visit(child)
            }
        }
    }

    /** 从字节码的 SourceFile 属性读取源文件名，例如 Foo.kt。 */
    private fun readSourceFileName(clazz: VirtualFile): String? {
        var name: String? = null
        try {
            clazz.inputStream.use { input ->
                ClassReader(input).accept(
                    object : ClassVisitor(Opcodes.ASM9) {
                        override fun visitSource(source: String?, debug: String?) {
                            name = source
                        }
                    },
                    ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES
                )
            }
        } catch (_: Exception) {
            return null
        }
        return name
    }
}
