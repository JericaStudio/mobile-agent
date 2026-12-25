package com.jerica.agent.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import kotlin.math.abs

data class ActionResult(val ok: Boolean, val message: String)

data class AppEntry(
    val label: String,
    val packageName: String,
    val isSystem: Boolean,
)

/**
 * Resolves installed launchable apps and opens them. Matching is deliberately
 * forgiving because small local models often write "微信", "打开微信" or an
 * English alias instead of an exact launcher label.
 */
class AppRepository(context: Context) {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager

    @Volatile
    private var cache: List<AppEntry>? = null

    fun launchableApps(): List<AppEntry> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val loaded = loadApps()
            cache = loaded
            return loaded
        }
    }

    private fun loadApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
        val self = appContext.packageName
        return resolved.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            val pkg = ai.packageName ?: return@mapNotNull null
            if (pkg == self) return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
            val system = runCatching {
                (pm.getApplicationInfo(pkg, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            }.getOrDefault(false)
            AppEntry(label = label.ifBlank { pkg }, packageName = pkg, isSystem = system)
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
    }

    /**
     * Names shown in the main model's system prompt: common system apps first,
     * then user apps. On phones whose launcher labels are English (or otherwise
     * localized, e.g. "Calculator") the matching Chinese alias is appended so a
     * Chinese task like "打开计算器" maps onto the installed app.
     */
    fun promptLabels(limit: Int = 80): List<String> {
        val entries = launchableApps()
        val out = LinkedHashSet<String>()
        SYSTEM_HINTS.forEach { hint ->
            entries.filter { it.label == hint || chineseAliasesFor(it.packageName).contains(hint) }
                .forEach { out.add(displayName(it)) }
        }
        entries.filter { !it.isSystem }.forEach { out.add(displayName(it)) }
        entries.forEach { out.add(displayName(it)) }
        return out.take(limit)
    }

    private fun chineseAliasesFor(packageName: String): List<String> =
        chineseAliasesByPackage[packageName].orEmpty()

    private fun displayName(e: AppEntry): String {
        val aliases = chineseAliasesFor(e.packageName).filter { it != e.label }.take(2)
        return if (aliases.isEmpty()) e.label else "${e.label}（${aliases.joinToString("/")}）"
    }

    fun launchApp(rawName: String?, rawPackage: String?): ActionResult {
        val entries = launchableApps()
        val requestedPackage = rawPackage?.trim()?.takeIf { it.isNotEmpty() }
        val requestedName = rawName?.trim()?.takeIf { it.isNotEmpty() }
        val selfPackage = appContext.packageName
        val selfHint = "不能打开 Jerica 自身。请把 name 换成用户任务里目标应用的名称，不要填 Jerica 或包名。"
        if (requestedPackage.equals(selfPackage, ignoreCase = true) ||
            requestedName?.equals(selfPackage, ignoreCase = true) == true ||
            requestedName?.equals("jerica", ignoreCase = true) == true
        ) {
            return ActionResult(false, selfHint)
        }

        var target: AppEntry? = null
        if (requestedPackage != null) {
            target = entries.firstOrNull { it.packageName.equals(requestedPackage, ignoreCase = true) }
                ?: entryFromLaunchIntent(requestedPackage)
        }
        if (target == null && requestedName != null) {
            val query = normalizeName(requestedName)
            // 1) exact package typed as name
            target = entries.firstOrNull { it.packageName.equals(query, ignoreCase = true) }
            // 2) known aliases -> package candidates
            if (target == null) {
                val candidates = lookupAliases(query)
                if (candidates != null) {
                    target = candidates.firstNotNullOfOrNull { pkg ->
                        entries.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
                            ?: entryFromLaunchIntent(pkg)
                    }
                }
            }
            // 3) exact launcher label
            if (target == null) {
                target = entries.firstOrNull { it.label.equals(query, ignoreCase = true) }
            }
            // 4) partial label match (prefer closest length and user-installed apps)
            if (target == null && query.length >= 2) {
                target = entries.filter { e ->
                    e.label.contains(query, ignoreCase = true) || query.contains(e.label, ignoreCase = true)
                }.sortedWith(compareBy<AppEntry> { abs(it.label.length - query.length) }.thenBy { it.isSystem }).firstOrNull()
            }
            // 5) package name fragment
            if (target == null && query.length >= 3) {
                target = entries.firstOrNull { it.packageName.contains(query, ignoreCase = true) }
            }
        }

        if (target == null) {
            val query = requestedName ?: requestedPackage.orEmpty()
            // A bundle id is never a launcher label; suggesting "Contacts" for
            // "com.example.foo" only confuses small models. Ask for a real name.
            if (PACKAGE_LIKE.matches(query)) {
                return ActionResult(false, "未找到包名为「$query」的应用。请把 name 换成用户任务里目标应用的显示名称，不要填包名。")
            }
            val suggestions = entries.filter { e ->
                query.isNotBlank() && (e.label.contains(query.take(2), ignoreCase = true) ||
                    e.label.take(2).contains(query.take(2), ignoreCase = true))
            }.map { it.label }.distinct().take(5)
            val hint = if (suggestions.isNotEmpty()) "相近的应用：${suggestions.joinToString("、")}"
            else "可用应用包括：${entries.take(8).joinToString("、") { it.label }} 等"
            return ActionResult(false, "未找到应用「$query」。$hint")
        }

        val launchIntent = pm.getLaunchIntentForPackage(target.packageName)
            ?: return ActionResult(false, "应用「${target.label}」无法启动（可能已停用或没有启动入口）")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            appContext.startActivity(launchIntent)
            ActionResult(true, "已打开应用「${target.label}」")
        } catch (t: Throwable) {
            ActionResult(false, "启动「${target.label}」失败：${t.message ?: "系统限制"}")
        }
    }

    private fun entryFromLaunchIntent(pkg: String): AppEntry? {
        val launch = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull() ?: return null
        if (launch.component == null && launch.`package` == null) return null
        val label = runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString().trim()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        val system = runCatching {
            (pm.getApplicationInfo(pkg, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        }.getOrDefault(false)
        return AppEntry(label, pkg, system)
    }

    private fun normalizeName(raw: String): String {
        var q = raw.trim().trim('「', '」', '“', '”', '"', '\'', ' ')
        if (q.lowercase().endsWith(".apk")) q = q.dropLast(4)
        q = q.removePrefix("打开").removePrefix("启动").removePrefix("运行").removePrefix("进入").trim()
        val lower = q.lowercase()
        if (lower.endsWith("应用") && q.length > 2) q = q.dropLast(2)
        if (lower.endsWith("app") && q.length > 3) q = q.dropLast(3)
        return q.trim()
    }

    private fun lookupAliases(query: String): List<String>? {
        val q = query.trim().lowercase()
        ALIASES[q]?.let { return it }
        val stripped = q.removeSuffix("应用").removeSuffix("app").removeSuffix("客户端").trim()
        ALIASES[stripped]?.let { return it }
        // Common spoken variants like "微信app" / "淘宝应用" were handled above.
        return null
    }

    companion object {
        private val PACKAGE_LIKE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        private val SYSTEM_HINTS = listOf(
            "设置", "相机", "相册", "图库", "时钟", "日历", "计算器", "录音机", "文件管理", "天气",
            "备忘录", "便签", "联系人", "电话", "信息", "浏览器", "应用商店", "地图", "邮件", "音乐",
        )

        // alias (lowercase) -> launchable package candidates in priority order
        private val ALIASES: Map<String, List<String>> = mapOf(
            "微信" to listOf("com.tencent.mm"),
            "wechat" to listOf("com.tencent.mm"),
            "支付宝" to listOf("com.eg.android.AlipayGphone"),
            "alipay" to listOf("com.eg.android.AlipayGphone"),
            "淘宝" to listOf("com.taobao.taobao", "com.taobao.litetao", "com.taobao.taobao.lite"),
            "taobao" to listOf("com.taobao.taobao", "com.taobao.litetao"),
            "京东" to listOf("com.jingdong.app.mall"),
            "拼多多" to listOf("com.xunmeng.pinduoduo"),
            "美团" to listOf("com.sankuai.meituan"),
            "饿了么" to listOf("me.ele"),
            "高德地图" to listOf("com.autonavi.minimap"),
            "高德" to listOf("com.autonavi.minimap"),
            "amap" to listOf("com.autonavi.minimap"),
            "百度地图" to listOf("com.baidu.BaiduMap"),
            "抖音" to listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite"),
            "douyin" to listOf("com.ss.android.ugc.aweme"),
            "快手" to listOf("com.smile.gifmaker", "com.kuaishou.nebula"),
            "哔哩哔哩" to listOf("tv.danmaku.bili", "com.bilibili.app.in", "tv.danmaku.bilibilihd"),
            "b站" to listOf("tv.danmaku.bili"),
            "bilibili" to listOf("tv.danmaku.bili"),
            "小红书" to listOf("com.xingin.xhs"),
            "微博" to listOf("com.sina.weibo"),
            "weibo" to listOf("com.sina.weibo"),
            "qq" to listOf("com.tencent.mobileqq"),
            "腾讯qq" to listOf("com.tencent.mobileqq"),
            "钉钉" to listOf("com.alibaba.android.rimet"),
            "飞书" to listOf("com.ss.android.lark"),
            "网易云音乐" to listOf("com.netease.cloudmusic"),
            "qq音乐" to listOf("com.tencent.qqmusic"),
            "设置" to listOf("com.android.settings", "com.miui.securitycenter", "com.coloros.safecenter", "com.huawei.systemmanager"),
            "settings" to listOf("com.android.settings"),
            "相机" to listOf("com.android.camera", "com.oplus.camera", "com.xiaomi.camera", "com.huawei.camera", "com.google.android.GoogleCamera", "com.sec.android.app.camera", "com.coloros.camera"),
            "camera" to listOf("com.android.camera", "com.oplus.camera", "com.xiaomi.camera", "com.huawei.camera", "com.google.android.GoogleCamera"),
            "相册" to listOf("com.coloros.gallery3d", "com.miui.gallery", "com.huawei.photos", "com.google.android.apps.photos", "com.sec.android.gallery3d", "com.android.gallery3d"),
            "图库" to listOf("com.coloros.gallery3d", "com.miui.gallery", "com.huawei.photos", "com.google.android.apps.photos"),
            "时钟" to listOf("com.coloros.alarmclock", "com.android.deskclock", "com.miui.clock", "com.huawei.deskclock", "com.google.android.deskclock"),
            "闹钟" to listOf("com.coloros.alarmclock", "com.android.deskclock", "com.miui.clock", "com.huawei.deskclock"),
            "日历" to listOf("com.android.calendar", "com.coloros.calendar", "com.miui.calendar", "com.huawei.calendar", "com.google.android.calendar"),
            "计算器" to listOf("com.android.calculator2", "com.coloros.calculator", "com.miui.calculator", "com.huawei.calculator", "com.google.android.calculator", "com.oneplus.calculator"),
            "calculator" to listOf("com.android.calculator2", "com.coloros.calculator", "com.miui.calculator", "com.google.android.calculator"),
            "录音机" to listOf("com.coloros.soundrecorder", "com.android.soundrecorder", "com.miui.soundrecorder", "com.huawei.soundrecorder", "com.google.android.SoundRecorder"),
            "文件管理" to listOf("com.coloros.filemanager", "com.android.fileexplorer", "com.miui.fileexplorer", "com.huawei.filemanager", "com.google.android.documentsui"),
            "文件" to listOf("com.coloros.filemanager", "com.android.fileexplorer", "com.miui.fileexplorer", "com.huawei.filemanager", "com.google.android.documentsui"),
            "天气" to listOf("com.coloros.weather2", "com.miui.weather2", "com.huawei.android.totemweather", "com.google.android.apps.weather"),
            "备忘录" to listOf("com.coloros.notepad", "com.miui.notes", "com.huawei.notepad", "com.google.android.keep", "com.samsung.android.app.notes"),
            "便签" to listOf("com.coloros.notepad", "com.miui.notes", "com.huawei.notepad", "com.google.android.keep", "com.samsung.android.app.notes"),
            "联系人" to listOf("com.android.contacts", "com.coloros.contacts", "com.google.android.contacts", "com.samsung.android.app.contacts"),
            "通讯录" to listOf("com.android.contacts", "com.coloros.contacts", "com.google.android.contacts", "com.samsung.android.app.contacts"),
            "电话" to listOf("com.android.dialer", "com.coloros.dialer", "com.google.android.dialer", "com.samsung.android.dialer", "com.android.contacts"),
            "拨号" to listOf("com.android.dialer", "com.coloros.dialer", "com.google.android.dialer", "com.samsung.android.dialer"),
            "信息" to listOf("com.android.mms", "com.coloros.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging"),
            "短信" to listOf("com.android.mms", "com.coloros.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging"),
            "浏览器" to listOf("com.android.chrome", "com.quark.browser", "com.UCMobile", "com.android.browser", "com.miui.browser", "com.huawei.browser", "com.coloros.browser", "com.heytap.browser", "org.mozilla.firefox"),
            "browser" to listOf("com.android.chrome", "com.quark.browser", "com.UCMobile", "org.mozilla.firefox"),
            "chrome" to listOf("com.android.chrome"),
            "夸克" to listOf("com.quark.browser"),
            "uc浏览器" to listOf("com.UCMobile"),
            "应用商店" to listOf("com.xiaomi.market", "com.heytap.market", "com.huawei.appmarket", "com.oppo.market", "com.tencent.android.qqdownloader", "com.android.vending"),
            "地图" to listOf("com.autonavi.minimap", "com.baidu.BaiduMap", "com.google.android.apps.maps", "com.tencent.map"),
            "邮件" to listOf("com.google.android.gm", "com.android.email", "com.netease.mail", "com.tencent.androidqqmail", "com.coloros.email"),
            "邮箱" to listOf("com.google.android.gm", "com.android.email", "com.netease.mail", "com.tencent.androidqqmail", "com.coloros.email"),
            "音乐" to listOf("com.netease.cloudmusic", "com.tencent.qqmusic", "com.kugou.android", "com.google.android.apps.youtube.music", "com.apple.android.music"),
            "12306" to listOf("com.MobileTicket"),
            "铁路12306" to listOf("com.MobileTicket"),
            "携程" to listOf("ctrip.android.view"),
            "大众点评" to listOf("com.dianping.v1"),
            "闲鱼" to listOf("com.taobao.idlefish"),
            "菜鸟" to listOf("com.cainiao.wireless"),
            "健康" to listOf("com.coloros.health", "com.miui.securitycenter", "com.huawei.health", "com.google.android.apps.fitness"),
            "钱包" to listOf("com.coloros.wallet", "com.mipay.wallet", "com.huawei.wallet", "com.google.android.apps.walletnfcrel"),
        ).mapValues { it.value.distinct() }

        /** package name -> Chinese aliases from [ALIASES], in declaration order. */
        private val chineseAliasesByPackage: Map<String, List<String>> by lazy {
            val map = LinkedHashMap<String, MutableList<String>>()
            ALIASES.forEach { (alias, packages) ->
                if (alias.any { it.code in 0x4E00..0x9FFF }) {
                    packages.forEach { pkg -> map.getOrPut(pkg) { ArrayList() }.add(alias) }
                }
            }
            map
        }
    }
}
