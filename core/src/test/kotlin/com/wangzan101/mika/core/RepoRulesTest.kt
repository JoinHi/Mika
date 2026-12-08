package com.wangzan101.mika.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 仓库规则里能机械检查的部分（原先写在 CLAUDE.md、CONTRIBUTING 里的文字）。失败信息说明规则本身和怎么改。
 * 存量例外冻结在各条的 baseline 里：只拦新增，不要求一次改完旧的。
 * 工作目录是 core/，仓库根是上一级。
 */
class RepoRulesTest {
    private val root = File("..").canonicalFile
    private val app = File(root, "app/src/main/java/com/wangzan101/mika")
    private val core = File(root, "core/src/main/kotlin/com/wangzan101/mika/core")

    private fun rel(f: File) = f.relativeTo(root).invariantSeparatorsPath
    private fun kt(dir: File) = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }
    private fun resource(name: String) = File(root, "core/src/test/resources/repo-rules/$name").readLines().filter { it.isNotBlank() }.toSet()

    /** 整行注释不算代码。 */
    private fun codeLines(f: File) = f.readLines().withIndex().filterNot { (_, l) ->
        val t = l.trim(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }

    @Test fun sourcesAreFound() {
        assertTrue("找不到源码目录（工作目录应为 core/）", app.isDirectory && core.isDirectory)
    }

    // ── 目录 ──

    /** 仓库根：交付给用户的配套程序放 companions/，开发脚本放 tools/，设计稿放 docs/design/。新的顶层目录或文件要先想清楚归哪。 */
    @Test fun repoRootHoldsOnlyKnownEntries() {
        val allowed = setOf(
            ".gitattributes", ".github", ".gitignore", "LICENSE", "NOTICE", "README.en.md", "README.md",
            "app", "build.gradle.kts", "companions", "core", "docs", "eval", "gradle", "gradle.properties",
            "gradlew", "gradlew.bat", "licenses", "openspec", "plugins", "settings.gradle.kts", "tools",
        )
        val tracked = gitFiles() ?: return
        val bad = tracked.map { it.substringBefore('/') }.toSet() - allowed
        assertTrue("仓库根出现了新条目 $bad：配套程序放 companions/，开发脚本放 tools/，设计稿、计划、原型放 docs/design/", bad.isEmpty())
    }

    @Test fun designDocsUseKnownFolders() {
        val allowed = setOf("specs", "plans", "prototypes", "acceptance")
        val tracked = gitFiles() ?: return
        val bad = tracked.filter { it.startsWith("docs/design/") }.map { it.removePrefix("docs/design/") }
            .filter { '/' !in it || it.substringBefore('/') !in allowed }
        assertTrue("docs/design/ 下只用 specs、plans、prototypes、acceptance 四个目录：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    /** 页面（@Composable 的 XxxScreen）放在所属功能包的 ui/ 子包里，不放功能包根目录，也不平铺在全局 ui/ 根目录。 */
    @Test fun pagesLiveInFeatureUiPackages() {
        val baseline = setOf(
            "capsule/CapsuleCardParts.kt",
            "proactive/ProactiveLearnScreen.kt",
            "proactive/ProactiveScreen.kt",
        )
        val page = Regex("""fun\s+[A-Z]\w*Screen\s*\(""")
        val bad = kt(app).filter { f ->
            val r = f.relativeTo(app).invariantSeparatorsPath
            r !in baseline && "@Composable" in f.readText() && codeLines(f).any { page.containsMatchIn(it.value) } &&
                !(r.contains("/ui/") || r.startsWith("ui/") && r.count { it == '/' } >= 2)
        }.map { it.relativeTo(app).invariantSeparatorsPath }.toList()
        assertTrue("页面要放进所属功能包的 ui/ 子包（如 settings/ui/、chat/ui/）；全局 ui/ 根目录只放共用的东西：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    /** core 新代码先放进已有的组，不随手新开只有一两个文件的顶层包。 */
    @Test fun coreHasNoTinyTopLevelPackages() {
        val baseline = setOf("capability", "personal")
        val bad = core.listFiles()!!.filter { it.isDirectory && it.name !in baseline }
            .map { it.name to kt(it).count() }.filter { it.second < 3 }
        assertTrue("core 新开的顶层包文件太少 $bad：先放进已有的组（agent、run、tool、cap、screen、safety、learn、model、device……）", bad.isEmpty())
    }

    // ── 清单组件 ──

    /** 系统里存着清单组件的全名（无障碍服务、磁贴、通知监听……），改名或挪包会让用户已开的授权失效。 */
    @Test fun manifestComponentsKeepTheirNames() {
        val golden = resource("manifest-components.txt")
        val now = manifestComponents()
        val gone = golden - now
        val added = now - golden
        assertTrue("清单组件不改包名、不改类名（系统里存着全名）。不见了：\n" + gone.joinToString("\n"), gone.isEmpty())
        assertTrue("新登记的清单组件，把这几行加进 core/src/test/resources/repo-rules/manifest-components.txt，以后就受保护：\n" +
            added.joinToString("\n"), added.isEmpty())
    }

    private fun manifestComponents(): Set<String> {
        val ns = Regex("""namespace\s*=\s*"([^"]+)"""").find(File(root, "app/build.gradle.kts").readText())!!.groupValues[1]
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(root, "app/src/main/AndroidManifest.xml"))
        val android = "http://schemas.android.com/apk/res/android"
        return listOf("activity", "activity-alias", "service", "receiver", "provider").flatMap { tag ->
            val nodes = doc.getElementsByTagName(tag)
            (0 until nodes.length).map { i ->
                val name = (nodes.item(i) as org.w3c.dom.Element).getAttributeNS(android, "name")
                "$tag\t" + if (name.startsWith(".")) ns + name else name
            }
        }.toSet()
    }

    // ── 品牌适配 ──

    /** 按品牌适配统一经过 core/device/DeviceProfile 认厂商族，认不出走通用做法；别处不再各自维护品牌名单。 */
    @Test fun vendorNamesOnlyInDeviceProfile() {
        val brand = Regex(""""(?i)(xiaomi|redmi|poco|oppo|oneplus|realme|vivo|iqoo|honor|huawei|samsung|nubia|redmagic|meizu|zte|motorola|lenovo|asus|tecno|infinix|transsion|hyperos|miui|coloros|oxygenos|magicos|originos|funtouch|harmonyos|emui|one ?ui|flyme)"""")
        val home = File(core, "device/DeviceProfile.kt").canonicalFile
        val bad = (kt(app) + kt(core)).filter { it.canonicalFile != home }.flatMap { f ->
            codeLines(f).filter { brand.containsMatchIn(it.value) }.map { "${rel(f)}:${it.index + 1}: ${it.value.trim()}" }
        }.toList()
        assertTrue("品牌名单只写在 core/device/DeviceProfile.kt（VendorFamily / SystemSkin），各处按 DeviceProfile 查，并留通用做法：\n" +
            bad.joinToString("\n"), bad.isEmpty())
    }

    // ── 模型服务商 ──

    /** 新增服务商要先审：主流可信、用户真有需求、不是借项目曝光引流；小众服务商和三方中转、聚合平台不收。 */
    @Test fun providerPresetsAreReviewed() {
        val golden = resource("providers.txt")
        val src = File(app, "settings/ProviderPresets.kt").readText()
        val now = Regex("""ProviderPreset\(\s*"([^"]+)"\s*,\s*ProviderConfig\.Kind\.\w+\s*,\s*"([^"]+)"""")
            .findAll(src).map { "${it.groupValues[1]}\t${it.groupValues[2]}" }.toSet()
        assertTrue("找不到服务商预设，ProviderPresets.kt 的写法变了，同步改这条测试", now.size > 5)
        val added = now - golden
        val gone = golden - now
        assertTrue("新增服务商 $added：先按审查要求过一遍（主流可信、用户真有需求、不是引流），通过后把这几行加进 " +
            "core/src/test/resources/repo-rules/providers.txt", added.isEmpty())
        assertTrue("服务商预设去掉了 $gone：确认后从 providers.txt 里删掉对应行", gone.isEmpty())
    }

    // ── 第三方署名 ──

    /** 文件头写明来自外部项目的源文件，必须在 licenses/THIRD_PARTY_NOTICES.md 里登记（写出完整路径或所在目录）。 */
    @Test fun adaptedFilesAreListedInNotices() {
        val notices = File(root, "licenses/THIRD_PARTY_NOTICES.md").readText()
        val listed = Regex("`([^`\\s]+)`").findAll(notices).map { it.groupValues[1] }.filter { '/' in it }.toList()
        val origin = Regex("""(?i)(copyright(?!.*mika authors)|(adapted|ported|derived|copied) from|\bportions\b|仿照|移植自|源自)""")
        val comment = Regex("""^\s*(\*|//|#|/\*)""")
        val exts = setOf("kt", "java", "py", "go", "c", "h", "cpp", "js", "ts", "sh", "rs")
        val bad = listOf("app/src", "core/src/main", "companions", "tools", "plugins").map { File(root, it) }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().onEnter { it.name != "build" && it.name != "node_modules" }.filter { it.isFile && it.extension in exts }.toList() }
            .filter { f -> f.useLines { ls -> ls.take(25).any { comment.containsMatchIn(it) && origin.containsMatchIn(it) } } }
            .map { rel(it) }
            .filter { path -> listed.none { l -> path == l || (l.endsWith("/") && path.startsWith(l)) } }
        assertTrue("这些文件的文件头写了外部出处，但 licenses/THIRD_PARTY_NOTICES.md 没登记（写完整路径）：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun noticesPointAtRealFiles() {
        val notices = File(root, "licenses/THIRD_PARTY_NOTICES.md").readText()
        val roots = listOf("app/", "core/", "companions/", "tools/", "plugins/", "licenses/", "docs/")
        val bad = Regex("`([^`\\s]+)`").findAll(notices).map { it.groupValues[1] }
            .filter { p -> roots.any { p.startsWith(it) } }.filterNot { File(root, it).exists() }.toList()
        assertTrue("THIRD_PARTY_NOTICES.md 里的路径不存在（文件挪过？）：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    /** 受 git 管的文件；没有 git（比如源码包）时跳过目录类检查。 */
    private fun gitFiles(): List<String>? = runCatching {
        val p = ProcessBuilder("git", "ls-files").directory(root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readLines()
        if (p.waitFor() == 0) out else null
    }.getOrNull()
}
