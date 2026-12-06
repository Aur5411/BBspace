// 文件路径: data/model/animeko/AniWebSourceCatalog.kt
//
// 「Web 站点源」清单 —— 来自 animeko 社区的视频源配置
// (https://sub.creamycake.org/v1/css1.json 与 /v1/bt1.json)。
//
// ★ 与 maccms 采集源(AniOnlineCatalog)的区别:
//   maccms 源是标准 JSON 接口, 一步拿到 m3u8;
//   web 源是普通网站, 要走「搜索页 → 详情页 → 播放页」三跳,
//   从播放页的 JS 配置里把直链抠出来。通用提取顺序(实测 MacCMS 系模板):
//     1. data-play="aHR0..." —— Base64(可能掺前缀垃圾字符), 找 aHR0(=http) 起点解码
//     2. player_aaaa = {...,"url":"..."} —— MacCMS 播放器全局变量
//     3. <iframe src> 一层嵌套, 进去再抽一次
//     4. 明文 https://...m3u8|mp4
//   以上在真实站点上验证: E-ACG / 去看吧 全链路 200 OK 拿到 m3u8。
//
// ★ 测速优先(用户要求): 播放前先并发测各站延迟, 快的源排前面、先请求;
//   实测同一部番在不同站的响应时间能差 3~7 倍, 这一步收益明显。
package com.android.purebilibili.data.model.animeko

/** 一个 web 站点源的解析配置。 */
data class AniWebSourceConfig(
    /** 源 id(会加 web_ 前缀)。 */
    val id: String,
    val name: String,
    val homepage: String,
    /** 搜索 URL 模板, {keyword} 占位。 */
    val searchUrl: String,
    /** 搜索时只取番剧名第一个词(部分站对长名搜索效果差)。 */
    val useOnlyFirstWord: Boolean = false,
)

/** web 站点源清单(与 animeko 社区 css1.json 对齐)。 */
object AniWebSourceCatalog {

    /**
     * 网页版番剧站源清单。
     *
     * ★ 2026-12 全量复测重排(脚本 probe_webfull2.mjs, 三跳复刻: 搜索→详情→播放页):
     *   下列 6 个站点走「标准 MacCMS 模板 + player_aaaa 明文 url」，
     *   播放页能直接抠出 m3u8，延迟 1.3~5.4s，全部保留并前置:
     *     叽哔动漫 / 番茄动漫 / 动漫共和国 / ssrfun / 影视森林 / 追剧影院
     *
     * ★ 2026-12 淘汰(播放器加密或空线路, 静态抓取永远拿不到直链, 不再占源位):
     *   - 森之屋 senfun.in      → 播放页无 player_aaaa、全文无 .m3u8（自研播放器）
     *   - 樱花动漫 yinghuazz.com → 播放页 line sid=1 的 url 字段是空串
     *   - 异世界 dmmiku.com     → url = "Tuzimi-1743570003"（播放器标识+密文）
     *   - 热播之家 rebozj.pro   → encrypt:3 + 十六进制密文
     *   - 秋之动漫 akianime.cc  → url = "Doki-<长hash>"（私有协议）
     *   - 樱花风车 605dm.com    → 搜索页无结果
     *   - 微动漫/七色番/嘀哩嘀哩/海星/girigiri → 搜索页链接数 0
     *   - 樱之空 skr2.cc        → HTTP 403；蚂蚁 mayi520.cc → fetch failed
     *   - E-ACG / 去看吧 / 新优酷 / 嘀嗒 → HTTP 403 或 Cloudflare 挑战页
     *   - 稀饭/2k/anonime7/海星/樱花(yinhuadm.xyz)/lumanman → 搜索页无结果或 404
     */
    val sources: List<AniWebSourceConfig> = listOf(
        // ---- 2026-12 实测「标准 MacCMS + 明文 m3u8」可出直链的源(按延迟升序) ----
        AniWebSourceConfig(
            id = "web_jibi", name = "叽哔动漫",
            homepage = "https://www.jibi.cc",
            searchUrl = "https://www.jibi.cc/index.php/vod/search.html?wd={keyword}",
            useOnlyFirstWord = true,
        ),
        AniWebSourceConfig(
            id = "web_fqdm", name = "番茄动漫",
            homepage = "https://www.fqdm.cc",
            searchUrl = "https://www.fqdm.cc/index.php/vod/search.html?wd={keyword}",
            useOnlyFirstWord = true,
        ),
        AniWebSourceConfig(
            id = "web_dmghg", name = "动漫共和国",
            homepage = "https://www.dmghg1.com",
            searchUrl = "https://www.dmghg1.com/index.php/vod/search.html?wd={keyword}",
            useOnlyFirstWord = true,
        ),
        AniWebSourceConfig(
            id = "web_hc34567", name = "影视森林",
            homepage = "http://www.hc34567.com",
            searchUrl = "http://www.hc34567.com/hcvodsearch/{keyword}----------1---.html",
        ),
        AniWebSourceConfig(
            id = "web_ssrfun", name = "ssrfun",
            homepage = "https://www.ssrfun.com",
            searchUrl = "https://www.ssrfun.com/vodsearch/-------------.html?wd={keyword}",
        ),
        AniWebSourceConfig(
            id = "web_pzlyw", name = "追剧影院",
            homepage = "https://pzlyw.com",
            searchUrl = "https://pzlyw.com/vodsearch/{keyword}----------1---.html",
        ),
    )

    /** bt1.json 里的 BT 聚合站(RSS)。 */
    /**
     * BT / 磁力源清单。
     *
     * ★ 2026-10 实测(中国直连, 「孤独摇滚」专项验证):
     *   - 蜜柑 mikanime.tv        ✅ 200, ~1.85s, 返回结果
     *   - AnimeGarden garden.breadio.wiki ✅ 200, ~2.5s(Atom)
     *   - nyaa.land               ❌ 403 + Cloudflare "Just a moment..." 挑战页,
     *                                非浏览器客户端永远拿不到数据, 已移除
     *   - nyaa.si / dmhy / acg.rip / bangumi.moe / miobt / acgnx  ❌ 超时(被墙)
     *   - kisssub(爱恋) / comicat(漫猫)  ⚠️ 站点可达但 RSS 的 keyword 参数无效
     *                                (任意关键词都返回全站最新 50 条), 不能当搜索源
     */
    val btSources: List<AniMediaSource> = listOf(
        AniMediaSource(
            id = "bt_animegarden",
            name = "AnimeGarden(BT)",
            kind = AniMediaSourceKind.BT.name,
            homepage = "https://garden.breadio.wiki",
            urlTemplate = "https://garden.breadio.wiki/feed.xml?filter=%5B%7B%22type%22%3A%22%E5%8A%A8%E7%94%BB%22%2C%22search%22%3A%5B%22{title}%22%5D%7D%5D",
            note = "动画 BT 资源聚合(Atom feed)",
        ),
    )

    /** 按 id 索引。 */
    val byId: Map<String, AniWebSourceConfig> = sources.associateBy { it.id }
}
