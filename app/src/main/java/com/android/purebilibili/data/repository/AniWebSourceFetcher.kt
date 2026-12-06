// 文件路径: data/repository/AniWebSourceFetcher.kt
//
// Web 站点源的「搜索 → 详情 → 播放页 → 直链」三跳抓取 + 站点测速。
//
// ★ 解析全部用正则而不是 jsoup: 这些站点(MacCMS 系)结构高度雷同,
//   核心就是 <a href> + Base64 播放数据, 正则足够且免去一个依赖。
//   链路已在真实站点验证(E-ACG / 去看吧 全链路 200 OK 拿到 m3u8)。
package com.android.purebilibili.data.repository

import com.android.purebilibili.core.network.animeko.AnimekoNetwork
import com.android.purebilibili.core.util.Logger
import com.android.purebilibili.data.model.animeko.AniMediaCandidate
import com.android.purebilibili.data.model.animeko.AniWebSourceConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val TAG = "AniWebSourceFetcher"

object AniWebSourceFetcher {

    // ★ 2026-10: 三跳抓取原本复用 AnimekoNetwork 的 15s/20s 慢客户端, 一个挂起的站
    //   能把整个源拖 30~60s（搜索关键字逐个重试 × 每步超时）。改用独立短超时客户端,
    //   并在 fetchEpisode 里加单源总时限, 保证烂站只损失自己的时间片。
    private val client = AnimekoNetwork.okHttpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** 单个 web 源的总检索时限(毫秒): 超过后放弃剩余关键字, 不拖累其它源。 */
    private const val SOURCE_DEADLINE_MS = 25_000L

    // ---------------------------------------------------------------
    // 站点测速(用户要求: 优先用最快的站)
    // ---------------------------------------------------------------

    /** 各站延迟缓存(host 毫秒); -1 = 不可达。TTL 10 分钟。 */
    private val latencyCache = ConcurrentHashMap<String, Pair<Long, Long>>()
    private const val LATENCY_TTL_MS = 10 * 60_000L

    /**
     * 并发测所有 web 源的首页延迟。
     *
     * @return sourceId -> 延迟毫秒(-1 = 不可达)。结果带 10 分钟缓存,
     *   换集/重进播放器不会反复全量测速。
     */
    suspend fun probeLatencies(sources: List<AniWebSourceConfig>): Map<String, Long> =
        coroutineScope {
            val now = System.currentTimeMillis()
            sources.map { cfg ->
                async(Dispatchers.IO) {
                    val cached = latencyCache[cfg.homepage]
                    if (cached != null && now - cached.second < LATENCY_TTL_MS) {
                        cfg.id to cached.first
                    } else {
                        cfg.id to measureLatency(cfg)
                    }
                }
            }.awaitAll().toMap()
        }

    private suspend fun measureLatency(cfg: AniWebSourceConfig): Long =
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            try {
                val request = Request.Builder()
                    .url(cfg.homepage)
                    .header("User-Agent", WEB_UA)
                    .head()
                    .build()
                client.newCall(request).execute().use { resp ->
                    val ms = System.currentTimeMillis() - t0
                    latencyCache[cfg.homepage] = (if (resp.isSuccessful) ms else -1L) to System.currentTimeMillis()
                    return@withContext if (resp.isSuccessful) ms else -1L
                }
            } catch (e: Exception) {
                // HEAD 被拒时退化成 GET
                try {
                    val req2 = Request.Builder().url(cfg.homepage).header("User-Agent", WEB_UA).build()
                    client.newCall(req2).execute().use { resp ->
                        val ms = System.currentTimeMillis() - t0
                        latencyCache[cfg.homepage] = (if (resp.isSuccessful) ms else -1L) to System.currentTimeMillis()
                        return@withContext if (resp.isSuccessful) ms else -1L
                    }
                } catch (e2: Exception) {
                    Logger.w(TAG, "测速失败 ${cfg.name}: ${e2.message}")
                    latencyCache[cfg.homepage] = -1L to System.currentTimeMillis()
                    -1L
                }
            }
        }

    /** 按延迟给源排序(不可达的排最后并置 -1)。 */
    fun sortByLatency(
        sources: List<AniWebSourceConfig>,
        latencies: Map<String, Long>,
    ): List<Pair<AniWebSourceConfig, Long>> =
        sources.map { it to (latencies[it.id] ?: -1L) }
            .sortedWith(compareBy<Pair<AniWebSourceConfig, Long>> { p -> if (p.second < 0) Long.MAX_VALUE else p.second })

    // ---------------------------------------------------------------
    // 三跳抓取
    // ---------------------------------------------------------------

    /**
     * 在一个 web 源里搜目标番剧的目标集。
     *
     * @return 找到时给一条候选; 找不到/任何一步失败给 null(调用方按「该源无结果」处理)。
     */
    suspend fun fetchEpisode(
        cfg: AniWebSourceConfig,
        subjectName: String,
        episodeSort: String,
        latencyMs: Long = -1L,
    ): AniMediaCandidate? = withContext(Dispatchers.IO) {
        val keywords = buildSearchKeywords(subjectName, cfg.useOnlyFirstWord)
        val startedNanos = System.nanoTime()
        for (keyword in keywords) {
            // 总时限: 超过 25s 就放弃这个源, 让其它源的结果先走
            if (System.nanoTime() - startedNanos > SOURCE_DEADLINE_MS * 1_000_000L) {
                Logger.w(TAG, "${cfg.name} 检索超时(${SOURCE_DEADLINE_MS / 1000}s), 放弃剩余关键字")
                return@withContext null
            }
            try {
                val candidate = tryKeyword(cfg, keyword, subjectName, episodeSort, latencyMs)
                if (candidate != null) return@withContext candidate
            } catch (e: Exception) {
                Logger.w(TAG, "${cfg.name} 搜「$keyword」失败: ${e.message}")
            }
        }
        null
    }

    private suspend fun tryKeyword(
        cfg: AniWebSourceConfig,
        keyword: String,
        subjectName: String,
        episodeSort: String,
        latencyMs: Long,
    ): AniMediaCandidate? {
        // 1. 搜索页 → 找名字匹配的条目链接
        val searchHtml = httpGet(cfg.searchUrl.replace("{keyword}", urlEncode(keyword))) ?: return null
        val hits = extractLinks(searchHtml)
            // ★ 2026-10: 搜索结果里会混入「分类页」(如 yinghuabb /vod/type/id/20.html、
            //   dmmiku /vod/show/id/22.html), 它们页面很大但永远没有剧集。必须先剔除,
            //   否则按「名字最短最优」会被分类页抢走, 导致该源判死。
            .filter { (href, _) -> !isCategoryOrListingPage(href) }
            .filter { (_, text) -> nameMatches(text, subjectName) }
            // preferShorterName: 名字最短的最可能是正片条目
            .sortedBy { (_, text) -> text.length }
        val detailUrl = hits.firstOrNull()?.first ?: return null

        // 2. 详情页 → 找目标集的播放链接
        val detailHtml = httpGet(detailUrl) ?: return null
        val playUrl = extractLinks(detailHtml)
            .map { (href, text) -> absolutize(href, detailUrl) to text }
            .filter { (href, text) ->
                isPlayLink(href, text) && episodeMatches(text, episodeSort)
            }
            .firstOrNull()?.first
            ?: extractLinks(detailHtml)
                .map { (href, text) -> absolutize(href, detailUrl) to text }
                .filter { (href, _) -> isPlayLink(href, "") && episodeMatches("", episodeSort) }
                .firstOrNull()?.first
            ?: return null

        // 3. 播放页 → 抠直链(必要时跟一层 iframe)
        val playHtml = httpGet(playUrl) ?: return null
        val video = extractVideoUrl(playHtml, playUrl)
            ?: return null

        return AniMediaCandidate(
            sourceId = cfg.id,
            sourceName = cfg.name,
            kind = com.android.purebilibili.data.model.animeko.AniMediaSourceKind.ONLINE.name,
            url = video,
            title = "$subjectName 第${episodeSort}话",
            quality = "web",
            subtitleGroup = cfg.name,
        )
    }

    // ---------------------------------------------------------------
    // HTML 解析工具
    // ---------------------------------------------------------------

    /** 抽取页面全部 <a href> 及其文本。 */
    private fun extractLinks(html: String): List<Pair<String, String>> =
        LINK_REGEX.findAll(html).mapNotNull { m ->
            val href = m.groupValues[1].trim()
            val text = m.groupValues[2].replace(TAG_STRIP_REGEX, "").trim()
            if (href.isEmpty() || href.startsWith("javascript")) null else href to text
        }.toList()

    private val LINK_REGEX =
        Regex("""<a\s[^>]*href=["']([^"']+)["'][^>]*>([\s\S]{0,200}?)</a>""", RegexOption.IGNORE_CASE)
    private val TAG_STRIP_REGEX = Regex("<[^>]+>")

    /** 名字匹配: 目标番剧名(或其关键词)出现在链接文本里。 */
    private fun nameMatches(text: String, subjectName: String): Boolean {
        if (text.isBlank()) return false
        val simplified = simplifyName(subjectName)
        return text.contains(simplified) || (simplified.length >= 3 && simplified.contains(text))
    }

    /** 去掉「第X季」「(TV)」等后缀, 提高搜索命中。 */
    private fun simplifyName(raw: String): String =
        raw.replace(Regex("[（(【\\[].*?[）)】\\]]"), " ")
            .replace(Regex("(?i)\\s*(第\\s*[0-9一二三四五六七八九十]+\\s*[季期部]|season\\s*\\d+|tv|剧场版|总集篇)\\s*"), " ")
            .replace(Regex("[！？。·・：:；;，,、—\\-]"), " ")
            .trim()

    private fun buildSearchKeywords(subjectName: String, onlyFirstWord: Boolean): List<String> {
        val raw = subjectName.trim()
        val simplified = simplifyName(raw)
        val firstWord = simplified.split(" ").firstOrNull().orEmpty()
        return buildList {
            add(raw)
            if (simplified != raw) add(simplified)
            if (onlyFirstWord && firstWord.length >= 2) add(firstWord)
        }.distinct().filter { it.isNotBlank() }
    }

    /** 相对链接转绝对。 */
    private fun absolutize(href: String, baseUrl: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        href.startsWith("/") -> baseUrl.substringBefore("//") + "//" +
            baseUrl.removePrefix("http://").removePrefix("https://").substringBefore('/') + href

        else -> baseUrl.substringBeforeLast('/') + "/" + href
    }

    /**
     * 是否是「分类页 / 列表页」(不是具体某部番的详情页)。
     *
     * ★ 实测(maccms 系): 搜索结果里常混入这类链接, 页面体积大且名字与之相近,
     *   会被「名字最短优先」选中, 之后在详情页永远找不到剧集 → 整个源白跑一趟。
     *   典型形态:
     *     - /index.php/vod/type/id/20.html      (分类)
     *     - /index.php/vod/show/id/22.html      (筛选)
     *     - /vod/show/...  /vod/type/...  /list/...  /vodsearch/...
     *   反面(真详情页): /index.php/vod/detail/id/7662.html、/voddetail/xxx.html。
     */
    private fun isCategoryOrListingPage(href: String): Boolean {
        val lower = href.lowercase()
        if (lower.contains("vod/detail") || lower.contains("voddetail") ||
            lower.contains("vod/play") || lower.contains("vodplay")
        ) {
            return false
        }
        return Regex("/(?:vod/)?(?:type|show|list|class|vodshow|vodtype)/").containsMatchIn(lower) ||
            Regex("/search(?:/|\\.|$)").containsMatchIn(lower) ||
            lower.contains("vodsearch")
    }

    /** 播放链接特征: vodplay/play/-数字-/ep 等路径, 且不是详情页/搜索页。 */
    private fun isPlayLink(href: String, text: String): Boolean {
        val lower = href.lowercase()
        if (lower.contains("search") || lower.contains("vodsearch")) return false
        // ★ 2026-10: 不能一律排除 index.php/vod —— 多数 maccms 站的播放页正是
        //   /index.php/vod/play/id/xxx/sid/1/nid/1.html。只排除其中的 detail/type/show。
        if (lower.contains("index.php/vod")) {
            return lower.contains("vod/play") || lower.contains("vodplay")
        }
        if (lower.contains("detail")) return false
        return lower.contains("play") || lower.contains("vodplay") ||
            Regex("/ep\\d+").containsMatchIn(lower) ||
            Regex("-\\d+-\\d+\\.html").containsMatchIn(lower) ||
            (text.isNotBlank() && Regex("第\\s*[0-9一二三四五六七八九十百]+\\s*[话話集]|^\\s*0*\\d{1,3}\\s*$").containsMatchIn(text))
    }

    /** 集数匹配(文案里能对上目标集数)。 */
    private fun episodeMatches(text: String, episodeSort: String): Boolean {
        val num = episodeSort.substringBefore('.').toIntOrNull() ?: return true
        val patterns = listOf(
            Regex("""第\s*0*$num\s*[话話集]"""),
            Regex("""[-–—]\s*0*$num(?:\D|$)"""),
            Regex("""\[\s*0*$num\s*]"""),
            Regex("""[Ee][Pp]\s*0*$num(?:\D|$)"""),
            Regex("""^0*$num$"""),
            Regex("""\s0*$num\s*$"""),
        )
        return patterns.any { it.containsMatchIn(text.trim()) }
    }

    // ---------------------------------------------------------------
    // 播放页直链提取(base64 → player_aaaa → iframe → 明文)
    // ---------------------------------------------------------------

    fun extractVideoUrl(html: String, pageUrl: String): String? {
        // 1) data-play="aHR0..." —— Base64, 可能掺前缀垃圾; aHR0 是 "http" 的 base64 前缀
        DATA_PLAY_REGEX.findAll(html).forEach { m ->
            val b64 = m.groupValues[1]
            val idx = b64.indexOf("aHR0")
            if (idx >= 0) {
                runCatching {
                    val cleaned = b64.substring(idx)
                    val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
                    String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
                }.getOrNull()?.let { decoded ->
                    if (decoded.startsWith("http") && VIDEO_HINT_REGEX.containsMatchIn(decoded)) {
                        return decoded
                    }
                }
            }
        }

        // 2) MacCMS 播放器全局变量 player_aaaa = {...,"url":"..."}
        //
        // ★★ 2026-12 关键修复 ★★
        //   旧正则: player_aaaa\s*=\s*\{[^}]*?"url"\s*:\s*"([^"]+)"
        //   `[^}]*?` 跨不过嵌套对象，而 MacCMS 标准模板里 player_aaaa 普遍带
        //   "vod_data":{"vod_name":"...","vod_class":"..."} 这一层，于是正则
        //   在第一个 `}` 处就停死，**任何**标准 MacCMS 播放页都提不到直链。
        //   实测后果: 叽哔 / 番茄 / 动漫共和国 / 影视森林 / 追剧影院 等站全部
        //   报 play-no-m3u8，被误判成「源失效」——其实站点好好的。
        //   现改为「先按括号配平切出整个 player_aaaa 对象，再在块内取 url」。
        extractPlayerUrl(html, pageUrl)?.let { return it }

        // 3) 明文直链
        PLAIN_VIDEO_REGEX.find(html)?.let { return it.value }

        // 4) iframe 一层嵌套
        IFRAME_REGEX.findAll(html).map { it.groupValues[1] }.forEach { iframeSrc ->
            val iframeUrl = absolutize(iframeSrc, pageUrl)
            if (iframeUrl.startsWith("http") && !iframeUrl.contains(pageUrl)) {
                val child = httpGet(iframeUrl) ?: return@forEach
                extractVideoUrl(child, iframeUrl)?.let { return it }
            }
        }
        return null
    }

    /**
     * 从 `player_xxx = {...}` 里取出可播地址。
     *
     * 兼容：
     *   - JSON 里 `\/` 转义的斜杠（MacCMS 一律这么输出）；
     *   - 页面存在多个播放器变量时，取第一个真的带 http 直链的；
     *   - 相对路径（如 `/20260116/xxx/index.m3u8`）按当前播放页 host 补全成绝对地址；
     *   - `encrypt != 0` 的站点（嘀嗒/热播之家/秋之动漫那类「播放器标识+加密串」）
     *     取不到 http 时会自然返回 null，交给上层按「该源不可用」处理。
     */
    private fun extractPlayerUrl(html: String, pageUrl: String): String? {
        PLAYER_VAR_REGEX.findAll(html).forEach { match ->
            // match.range.last 指向 `{`（正则以 `\{` 结尾）
            val block = sliceBalancedJson(html, match.range.last) ?: return@forEach
            PLAYER_URL_FIELD_REGEX.findAll(block).forEach fieldLoop@ { field ->
                val url = field.groupValues[1].replace("\\/", "/").trim()
                if (url.isEmpty()) return@fieldLoop
                if (!VIDEO_HINT_REGEX.containsMatchIn(url)) return@fieldLoop
                return if (url.startsWith("http")) url else absolutize(url, pageUrl)
            }
        }
        return null
    }

    /**
     * 从 [braceStart] 处的 `{` 开始，按括号配平（跳过字符串内部）切出完整 JSON 块。
     * 找不到配平就直接返回 null（不猜）。
     */
    private fun sliceBalancedJson(html: String, braceStart: Int): String? {
        if (braceStart !in html.indices || html[braceStart] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        val limit = minOf(html.length, braceStart + MAX_PLAYER_BLOCK_CHARS)
        for (i in braceStart until limit) {
            val c = html[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return html.substring(braceStart, i + 1)
                }
            }
        }
        return null
    }

    private val DATA_PLAY_REGEX = Regex("""data-play=["']([A-Za-z0-9+/=]{20,})["']""")

    /** 匹配所有播放器变量声明，如 `player_aaaa = {`、`player_video={"`。 */
    private val PLAYER_VAR_REGEX = Regex("player_[A-Za-z0-9_]+\\s*=\\s*\\{")

    /** 在 player 对象块里取 "url" 字段（值为空串的行也会匹配，由调用方过滤）。 */
    private val PLAYER_URL_FIELD_REGEX = Regex("\"url\"\\s*:\\s*\"([^\"]*)\"")

    /** 单个播放器对象的扫描上限，防止畸形页面把整个 HTML 反复扫一遍。 */
    private const val MAX_PLAYER_BLOCK_CHARS = 8_000

    private val PLAIN_VIDEO_REGEX = Regex("""https?://[^"'<>\s\\]+\.(?:m3u8|mp4)[^"'<>\s\\]*""")
    private val IFRAME_REGEX = Regex("""<iframe[^>]+(?:src|data-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val VIDEO_HINT_REGEX = Regex("""\.(m3u8|mp4)($|[?#])""")

    private fun httpGet(url: String): String? = try {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .build()
        client.newCall(request).execute().use { resp ->
            if (resp.isSuccessful) resp.body.string().orEmpty().ifEmpty { null } else null
        }
    } catch (e: Exception) {
        null
    }

    private fun urlEncode(value: String): String =
        runCatching { java.net.URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)

    private const val WEB_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
}
