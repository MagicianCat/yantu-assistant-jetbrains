package com.taikang.yantu.ui

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import java.awt.Point
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.ide.ui.LafManagerListener
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import com.taikang.yantu.chat.ChatService
import com.taikang.yantu.platform.YantuPlatformService
import com.taikang.yantu.platform.PlatformUrlResolver
import com.taikang.yantu.platform.WindowsPlatformConfig
import com.taikang.yantu.skills.SkillService
import com.taikang.yantu.skills.RulesInstaller
import com.taikang.yantu.skills.AsdmInstaller
import com.taikang.yantu.platform.PlatformApi
import com.intellij.openapi.ui.Messages
import java.nio.file.Files
import java.nio.file.Path
import com.taikang.yantu.wiki.WikiService
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager

class JcefChatView(private val project: Project) : Disposable {
    private val browser = JBCefBrowser()
    private val query = JBCefJSQuery.create(browser)
    private val closed = AtomicBoolean(false)
    private val firstAuthenticatedPaint = AtomicBoolean(false)
    private val chat = ChatService.get()
    private val skills = SkillService()
    private val asdmInstaller = AsdmInstaller()
    private val rulesInstaller = RulesInstaller()
    private val wiki = WikiService()
    private val subscription: AutoCloseable
    private val themeConnection = ApplicationManager.getApplication().messageBus.connect(this)
    private val visibilityListener = HierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && browser.component.isShowing) scheduleRepaint()
    }
    val component: JComponent = browser.component

    init {
        chat.setProjectRoot(project.basePath)
        themeConnection.subscribe(LafManagerListener.TOPIC, LafManagerListener { updateTheme() })
        browser.component.addHierarchyListener(visibilityListener)
        query.addHandler { raw ->
            if (raw.length <= 65_536) {
                val message = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                if (message != null) runCatching { dispatch(message) }.onFailure { failure ->
                    LOG.warn("webview command failed", failure)
                    chat.notice("error", failure.message ?: "操作失败")
                }
            }
            null
        }
        subscription = chat.subscribe(::deliver)
        ApplicationManager.getApplication().executeOnPooledThread {
            val js = javaClass.getResourceAsStream("/webview/app.js")?.bufferedReader()?.use { it.readText() } ?: return@executeOnPooledThread
            val css = javaClass.getResourceAsStream("/webview/app.css")?.bufferedReader()?.use { it.readText() } ?: return@executeOnPooledThread
            val nonce = ByteArray(16).also(SecureRandom()::nextBytes).let { Base64.getEncoder().encodeToString(it) }
            val bridge = query.inject("JSON.stringify(message)")
            val theme = currentTheme()
            val html = """<!doctype html><html lang="zh-CN" data-yantu-theme="$theme"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-$nonce'; style-src 'nonce-$nonce'; connect-src 'none'; img-src data:;"><style nonce="$nonce">$css #root{position:relative;isolation:isolate;transform:translateZ(0);background:var(--sidebar-background);} #yantu-startup{position:absolute;inset:0;padding:16px;background:var(--sidebar-background);color:var(--foreground);}</style></head><body><div id="root"></div><div id="yantu-startup" role="status">正在加载研枢·研发助手…</div><script nonce="$nonce">window.yantuManagedWindows=${WindowsPlatformConfig.enabled()};window.yantuHost={postMessage:function(message){if(message.type==='ready'){document.getElementById('yantu-startup').hidden=true;}$bridge}};window.setTimeout(function(){var status=document.getElementById('yantu-startup');if(!status.hidden){status.textContent='研枢·研发助手页面加载失败，请重新打开工具窗口。';window.yantuHost.postMessage({type:'webview-load-timeout'});}},8000);window.yantuHostEvent=function(data){window.dispatchEvent(new MessageEvent('message',{data:data}));};</script><script type="module" nonce="$nonce">$js</script></body></html>"""
            SwingUtilities.invokeLater {
                if (!closed.get()) {
                    browser.loadHTML(html)
                    scheduleRepaint()
                }
            }
        }
    }

    private fun dispatch(message: JsonObject) {
        val type = message.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        fun id(key: String) = message.get(key)?.takeIf { it.isJsonPrimitive }?.asString
            ?.takeIf { it.matches(Regex("[A-Za-z0-9._:-]{1,256}")) } ?: throw IllegalArgumentException("$key 格式无效")
        when (type) {
            "ready" -> {
                LOG.info("Yantu chat WebView initialized")
                SwingUtilities.invokeLater { if (!closed.get()) scheduleRepaint() }
                chat.execute { chat.bootstrap() }
            }
            "webview-load-timeout" -> LOG.warn("Yantu chat WebView did not initialize")
            "refresh" -> chat.execute { chat.bootstrap() }
            "refresh-sessions" -> chat.execute { chat.refreshSessions() }
            "login" -> chat.login()
            "logout" -> chat.execute { chat.logout() }
            "new-session" -> chat.execute { chat.newSession() }
            "select-session" -> chat.execute { chat.selectSession(id("sessionKey")) }
            "delete-session" -> chat.execute { chat.deleteSession(id("sessionKey")) }
            "send-message" -> {
                val content = message.get("content")?.asString ?: ""
                require(content.trim().length in 1..10_000)
                chat.execute { chat.sendMessage(content) }
            }
            "cancel-run" -> chat.execute { chat.cancelRun() }
            "configure" -> {
                require(!WindowsPlatformConfig.enabled()) { "Windows 版平台地址不可修改" }
                val base = message.get("apiBaseUrl")?.asString ?: throw IllegalArgumentException("地址不能为空")
                chat.execute {
                    YantuPlatformService.get().configure(base)
                    message.get("webBaseUrl")?.asString?.takeIf { it.isNotBlank() }?.let(YantuPlatformService.get()::configureWeb)
                    chat.bootstrap()
                }
            }
            "open-detail" -> {
                val detail = message.get("detailPath")?.asString ?: throw IllegalArgumentException("详情链接缺失")
                chat.execute { BrowserUtil.browse(PlatformUrlResolver.checkedDetail(YantuPlatformService.get().snapshot().webBaseUrl, detail).toASCIIString()) }
            }
            "open-external-url" -> {
                val raw = message.get("url")?.asString ?: throw IllegalArgumentException("网页链接缺失")
                val target = PlatformUrlResolver.external(YantuPlatformService.get().snapshot().webBaseUrl, raw)
                chat.execute { BrowserUtil.browse(target.toASCIIString()) }
            }
            "install-skill", "install-all" -> {
                val runKey = id("runKey")
                val keys = if (type == "install-all") chat.recommendedKeys(runKey) else listOf(id("skillKey"))
                chat.execute {
                    val result = skills.install(project, runKey, keys, chat.currentOsType())
                    if (result.installed.isNotEmpty()) { chat.refreshSkillStatus(); chat.notice("info", "已安装：${result.installed.joinToString("、")}") }
                    if (result.failures.isNotEmpty()) chat.notice("error", "部分 Skill 打包失败：${result.failures.joinToString("；")}")
                }
            }
            "wiki-metadata-request" -> {
                val documentId = message.get("documentId")?.asLong?.takeIf { it > 0 } ?: throw IllegalArgumentException("文档 ID 无效")
                chat.execute {
                    val title = runCatching { wiki.title(documentId) }.getOrDefault("文档已不可访问")
                    deliver(JsonObject().apply { addProperty("type", "wiki-metadata"); addProperty("documentId", documentId); addProperty("title", title) })
                }
            }
            "asdm-metadata-request" -> {
                val assetId = message.get("assetId")?.asLong?.takeIf { it > 0 } ?: throw IllegalArgumentException("工具包 ID 无效")
                chat.execute {
                    val title = runCatching { PlatformApi().asdmToolTitle(assetId) }.getOrDefault("工具包已不可访问")
                    deliver(JsonObject().apply { addProperty("type", "asdm-metadata"); addProperty("assetId", assetId); addProperty("title", title) })
                }
            }
            "download-wiki" -> {
                val ids = message.get("documentIds")?.asJsonArray?.map { it.asLong } ?: throw IllegalArgumentException("文档 ID 缺失")
                chat.execute {
                    val saved = wiki.download(ids)
                    if (saved != null) chat.notice("info", "已保存 ${ids.distinct().size} 篇 Wiki 文档：$saved")
                }
            }
            "install-asdm-tool" -> {
                val assetId = message.get("assetId")?.asLong?.takeIf { it > 0 } ?: throw IllegalArgumentException("工具包 ID 无效")
                chat.execute { installAsdm(assetId) { PlatformApi().downloadAsdmTool(assetId) } }
            }
            "use-resource-archive" -> {
                val runKey = id("runKey")
                val itemId = id("itemId")
                chat.execute { useResource(runKey, itemId) }
            }
            "download-resource-wikis" -> {
                val runKey = id("runKey")
                val ids = message.get("itemIds")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.map { it.asString }?.distinct() ?: error("缺少 Wiki 文档 ID")
                require(ids.size in 1..20) { "文档数量无效" }
                chat.execute {
                    require(ids.all { chat.archiveItem(runKey, it)?.get("type")?.asString == "DOCUMENT" }) { "当前会话没有该 Wiki 文档" }
                    val saved = wiki.save("wiki-documents.zip", true) { PlatformApi().resourceWikis(runKey, ids) }
                    if (saved != null) showSuccess("已下载 ${ids.size} 篇 Wiki 文档")
                }
            }
            "retry-updates" -> chat.execute { chat.checkUpdates() }
            "dismiss-updates" -> chat.dismissUpdates()
            "install-updates" -> {
                val keys = message.get("skillKeys")?.asJsonArray?.map { it.asString } ?: throw IllegalArgumentException("更新项缺失")
                chat.execute { chat.installUpdates(project, keys) }
            }
            else -> chat.notice("error", "该功能正在接入：$type")
        }
    }
    private fun useResource(runKey: String, itemId: String) {
        val item = chat.archiveItem(runKey, itemId) ?: error("当前会话没有该资源，请重新查询")
        val download = { PlatformApi().resourceDownload(runKey, itemId) }
        when (item.get("type").asString) {
            "ASDM-TOOL" -> installAsdm(item.get("assetId")?.asLong, download)
            "DOCUMENT", "CONTEXT" -> {
                val zip = item.get("type").asString == "CONTEXT"
                val extension = if (zip) ".zip" else ".md"
                val title = item.get("title").asString.map { char ->
                    if (char.code < 32 || char in setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')) '_' else char
                }.joinToString("").trim().take(150).ifBlank { if (zip) "上下文包" else "Wiki 文档" }
                val name = if (title.endsWith(extension, true)) title else title + extension
                if (wiki.save(name, zip, download) != null) showSuccess(if (zip) "上下文 ZIP 已保存" else "Wiki 文档已保存")
            }
            "RULES" -> {
                val projectRoot = project.basePath?.let(Path::of)?.takeIf(Files::isDirectory)
                val options = if (projectRoot == null) arrayOf("全局", "取消") else arrayOf("项目", "全局", "取消")
                var choice = -1
                SwingUtilities.invokeAndWait {
                    choice = Messages.showDialog(project, "选择安装到项目的 .codebuddy/rules 或全局的 ~/.codebuddy/rules。",
                        "选择规约安装位置", options, 0, Messages.getQuestionIcon())
                }
                val scope = options.getOrNull(choice)
                val root = when (scope) {
                    "项目" -> projectRoot ?: return
                    "全局" -> Path.of(System.getProperty("user.home"))
                    else -> return
                }
                val count = rulesInstaller.install(download(), root) { names ->
                    confirm("目标位置已有 ${names.size} 个同名规约文件（${names.take(5).joinToString("、")}），是否覆盖？")
                }
                if (count != null) showSuccess("已安装 ${count} 个规约文件到${scope}的 .codebuddy/rules 文件夹")
            }
        }
    }

    private fun installAsdm(assetId: Long?, download: () -> ByteArray) {
        val root = project.basePath?.let(Path::of)?.takeIf(Files::isDirectory)
            ?: error("请先打开项目，再安装 ASDM 工具包")
        if ((Files.exists(root.resolve(".asdm")) || Files.exists(root.resolve(".codebuddy/commands"))) &&
            !confirm("安装将替换项目中的 .asdm，并清空重建 .codebuddy/commands。是否继续？")) return
        val count = asdmInstaller.install(download(), root, assetId)
        chat.refreshProjectStatus()
        showSuccess("ASDM 工具包已安装到当前项目的 .asdm 文件夹，生成 $count 个 CodeBuddy 命令。")
    }

    private fun confirm(message: String): Boolean {
        var answer = Messages.NO
        SwingUtilities.invokeAndWait {
            answer = Messages.showYesNoDialog(project, message, "确认覆盖", Messages.getWarningIcon())
        }
        return answer == Messages.YES
    }

    private fun showSuccess(message: String) {
        SwingUtilities.invokeLater {
            if (!closed.get() && component.isShowing) {
                JBPopupFactory.getInstance().createHtmlTextBalloonBuilder(message, MessageType.INFO, null)
                    .setFadeoutTime(6000).createBalloon().show(
                        RelativePoint(component, Point(24, (component.height - 56).coerceAtLeast(0))), Balloon.Position.above
                    )
            }
        }
    }

    private fun deliver(event: JsonObject) {
        val payload = event.toString()
        SwingUtilities.invokeLater {
            if (!closed.get()) {
                browser.cefBrowser.executeJavaScript("window.yantuHostEvent($payload);", "", 0)
                if (event.get("authenticated")?.asBoolean == true && firstAuthenticatedPaint.compareAndSet(false, true)) {
                    scheduleRepaint()
                }
            }
        }
    }
    private fun updateTheme() {
        SwingUtilities.invokeLater {
            if (!closed.get()) browser.cefBrowser.executeJavaScript(
                "document.documentElement.setAttribute('data-yantu-theme', '${currentTheme()}');", "", 0)
        }
    }
    private fun currentTheme(): String {
        val background = UIManager.getColor("Panel.background") ?: return "light"
        val brightness = 0.2126 * background.red + 0.7152 * background.green + 0.0722 * background.blue
        return if (brightness < 128) "dark" else "light"
    }
    private fun scheduleRepaint() {
        for (delay in intArrayOf(100, 500)) Timer(delay) {
            if (!closed.get() && browser.component.isShowing && browser.component.width > 0 && browser.component.height > 0) {
                browser.cefBrowser.wasResized(browser.component.width, browser.component.height)
                browser.component.revalidate()
                browser.component.repaint()
            }
        }.apply { isRepeats = false; start() }
    }
    override fun dispose() {
        closed.set(true)
        browser.component.removeHierarchyListener(visibilityListener)
        subscription.close()
        Disposer.dispose(query)
        Disposer.dispose(browser)
    }
    companion object { private val LOG = Logger.getInstance(JcefChatView::class.java) }
}
