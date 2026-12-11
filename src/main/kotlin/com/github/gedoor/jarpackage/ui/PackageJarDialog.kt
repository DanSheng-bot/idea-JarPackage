package com.github.gedoor.jarpackage.ui

import com.github.gedoor.jarpackage.pack.PackageService
import com.github.gedoor.jarpackage.pack.impl.AllPacker
import com.github.gedoor.jarpackage.pack.impl.EachPacker
import com.github.gedoor.jarpackage.util.BuildFreshnessChecker
import com.github.gedoor.jarpackage.util.Messages
import com.github.gedoor.jarpackage.util.Util
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.observable.properties.PropertyGraph
import com.intellij.openapi.observable.util.not
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages.showErrorDialog
import com.intellij.psi.JavaDirectoryService
import com.intellij.psi.PsiManager
import com.intellij.task.ProjectTaskManager
import com.intellij.ui.dsl.builder.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.*
import javax.swing.JComponent
import kotlin.coroutines.resume
import com.intellij.openapi.module.Module as IdeaModule

class PackageJarDialog(private val dataContext: DataContext) : DialogWrapper(true) {

    private val project: Project = dataContext.getData(CommonDataKeys.PROJECT)!!
    private val module: IdeaModule = dataContext.getData(LangDataKeys.MODULE)!!
    private val virtualFiles = dataContext.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)!!

    // 状态变量
    private val propertyGraph = PropertyGraph()
    private var jarName = ""
    private var exportPath = ""
    private val exportEachProp = propertyGraph.property(false)
    private var fastMode = true

    private val properties = Properties()
    private val tempFile =
        File(project.basePath + File.separator + ".idea" + File.separator + "package-path.properties")

    private lateinit var mainPanel: DialogPanel

    init {
        title = "Package Jars"
        isResizable = false
        loadData() // 初始化数据
        init() // 必须调用，否则界面不显示
    }

    override fun createCenterPanel(): JComponent {
        mainPanel = panel {

            // 第1行：Jar Name
            row("Jar name:") {
                textField()
                    .bindText({ jarName }, { jarName = it })
                    .columns(COLUMNS_MEDIUM)
                    .enabledIf(exportEachProp.not())
                    .comment("The name of the generated .jar file")
            }

            // 第2行：Output Path
            row("Output path:") {
                val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                    .withTitle("Select Output Path")

                @Suppress("UnstableApiUsage")
                textFieldWithBrowseButton(descriptor, project) { it.path }
                    .bindText({ exportPath }, { exportPath = it })
                    .align(AlignX.FILL)
            }

            // 第3行：选项组
            group("Options") {
                row {
                    checkBox("Export each children")
                        .bindSelected(exportEachProp)

                    checkBox("Fast mode")
                        .bindSelected({ fastMode }, { fastMode = it })
                }
            }
        }
        return mainPanel
    }


    override fun doOKAction() {
        // 更新内部状态
        mainPanel.apply()

        val nameInput = jarName.trim()
        val finalJarName = if (nameInput.lowercase().endsWith(".jar")) nameInput else "$nameInput.jar"
        Messages.clear(project)

        if (!Util.matchFileNamingConventions(finalJarName)) {
            showErrorDialog(project, "Please set a valid name for the output jar", "Invalid Name")
            return
        }

        val outDir = File(exportPath.trim())
        if (!outDir.exists()) {
            runCatching {
                outDir.mkdirs()
            }.onFailure {
                showErrorDialog(
                    project,
                    "The selected output path does not exist and make dir error",
                    "Path Error"
                )
                return
            }
        }

        saveSettings()
        super.doOKAction() // 关闭窗口

        // 执行打包逻辑
        val packager = if (exportEachProp.get()) {
            EachPacker(dataContext, exportPath.trim())
        } else {
            AllPacker(dataContext, exportPath.trim(), finalJarName)
        }
        //提交保存所有打开文档
        FileDocumentManager.getInstance().saveAllDocuments()
        ApplicationManager.getApplication().invokeAndWait {
            // 空块，作用：等待UI消息队列执行完毕，保证save任务落盘
        }
        val packageService = project.service<PackageService>()
        Messages.info(project, "start build")
        packageService.coroutineScope.launch {
            // 1. 编译（快模式为增量 build，否则为完整 rebuild）
            if (!executeBuild(project, module, fastMode)) return@launch

            // 2. 刷新编译产物并检测是否有 class 落后于源码（增量编译偶尔会漏编译）
            val outputRoots = BuildFreshnessChecker.resolveOutputRoots(module)
            if (outputRoots.isEmpty()) {
                Messages.error(project, "Cannot locate compiler output directory, package aborted")
                return@launch
            }
            var stale = BuildFreshnessChecker.findStale(module, outputRoots)

            // 3. 快模式下发现过期产物，自动改为完整 rebuild 再复检
            if (stale.isNotEmpty() && fastMode) {
                Messages.info(project, "检测到 ${stale.size} 个类的编译产物落后于源码，正在完整重新编译…")
                if (!executeBuild(project, module, false)) return@launch
                BuildFreshnessChecker.resolveOutputRoots(module) // rebuild 后再次刷新 VFS
                stale = BuildFreshnessChecker.findStale(module, outputRoots)
            }

            // 4. 仍然过期则中止打包并明确报错，避免打出旧代码
            if (stale.isNotEmpty()) {
                val details = stale.joinToString("\n") { it.source.path }
                Messages.error(project, "检测到过期的编译产物，已中止打包：\n$details")
                ApplicationManager.getApplication().invokeLater {
                    showErrorDialog(
                        project,
                        "以下源码的编译产物不是最新，已中止打包：\n\n$details\n\n" +
                                "请确认编译成功，或取消 Fast mode 后重试。",
                        "Stale Compiled Classes"
                    )
                }
                return@launch
            }

            // 5. 编译产物均为最新，执行打包
            packager.invoke()
        }
    }

    suspend fun executeBuild(project: Project, ideaModule: IdeaModule, useFastMode: Boolean = fastMode): Boolean {
        val taskManager = ProjectTaskManager.getInstance(project)
        // 直接等待本次 build/rebuild 的 Promise，避免被其它构建完成的全局事件提前唤醒
        return suspendCancellableCoroutine { continuation ->
            val promise = if (useFastMode) {
                taskManager.build(ideaModule)
            } else {
                taskManager.rebuild(ideaModule)
            }
            promise.onSuccess { result ->
                continuation.resume(!result.hasErrors() && !result.isAborted)
            }.onError {
                continuation.resume(false)
            }
        }
    }

    // --- 数据持久化逻辑
    private fun loadData() {
        try {
            if (tempFile.exists()) {
                FileInputStream(tempFile).use { properties.load(it) }
            }

            val key = getPropertyKey()

            // 1. 尝试从属性文件读取
            val savedJarName = properties.getProperty("JAR_$key")

            if (savedJarName != null) {
                jarName = savedJarName
            } else {
                // 2. 如果没存过，计算默认值
                val names = virtualFiles.mapNotNull { file ->
                    PsiManager.getInstance(project).findDirectory(file)?.let {
                        JavaDirectoryService.getInstance().getPackage(it)?.qualifiedName
                    }
                }

                var defaultName = Util.getTheSameStart(names)
                if (defaultName.isEmpty()) {
                    defaultName = module.name
                }

                if (defaultName.endsWith(".")) {
                    defaultName = defaultName.substring(0, defaultName.lastIndexOf("."))
                }
                jarName = defaultName
            }

            // 3. 读取路径逻辑
            exportPath = properties.getProperty(key)
                ?: (File(project.basePath!!).parent + File.separator + "JAR")

        } catch (e: Exception) {
            Messages.error(project, e.toString())
        }
    }

    private fun saveSettings() {
        try {
            val key = getPropertyKey()
            properties.setProperty("JAR_$key", jarName)
            properties.setProperty(key, exportPath)
            FileOutputStream(tempFile).use { properties.store(it, "Updated by Kotlin UI DSL") }
        } catch (e: Exception) {
            Messages.info(project, e.toString())
        }
    }

    private fun getPropertyKey(): String {
        val pKey = StringBuilder("MDL_${module.name}")
        for (file in virtualFiles) {
            val psiDirectory = PsiManager.getInstance(project).findDirectory(file)
            if (psiDirectory != null) {
                val psiPackage = JavaDirectoryService.getInstance().getPackage(psiDirectory)
                if (psiPackage != null) {
                    pKey.append("_PKG_").append(psiPackage.qualifiedName)
                }
            }
        }
        return pKey.toString().replace('.', '_')
    }
}