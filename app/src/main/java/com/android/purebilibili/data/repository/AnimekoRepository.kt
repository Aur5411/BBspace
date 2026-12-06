// 文件路径: data/repository/AnimekoRepository.kt
//
// 追番模块数据仓库: 全部走 https://api.animeko.org (ANI 服务端)。
// 不使用 B 站任何接口 / 登录态, 也不使用 ANI 账号。
package com.android.purebilibili.data.repository

import com.android.purebilibili.core.network.animeko.AnimekoNetwork
import com.android.purebilibili.core.util.Logger
import com.android.purebilibili.data.model.animeko.ANI_SEASON_ID_LATEST
import com.android.purebilibili.data.model.animeko.AniAiringDay
import com.android.purebilibili.data.model.animeko.AniAnimeSchedule
import com.android.purebilibili.data.model.animeko.AniDanmaku
import com.android.purebilibili.data.model.animeko.AniRecommendPage
import com.android.purebilibili.data.model.animeko.AniRelatedCharacter
import com.android.purebilibili.data.model.animeko.AniReviewPage
import com.android.purebilibili.data.model.animeko.AniEpisodeCommentPage
import com.android.purebilibili.data.model.animeko.AniSeasonId
import com.android.purebilibili.data.model.animeko.AniScheduleItem
import com.android.purebilibili.data.model.animeko.AniStaffMember
import com.android.purebilibili.data.model.animeko.AniSubjectBrief
import com.android.purebilibili.data.model.animeko.AniSubjectDetail
import com.android.purebilibili.data.model.animeko.AniTrends
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "AnimekoRepository"

/** 短评分页大小。服务端单页上限约 100, 取 20 兼顾首屏速度与翻页次数。 */
const val ANI_REVIEW_PAGE_SIZE = 20

/** 番剧首页各页签的单页条数。 */
const val ANI_BROWSE_PAGE_SIZE = 30

/**
 * 服务端 pageSize 上限: 实测 /v2/subjects/search 传 limit=100 有效,
 * 再大没有验证过, 统一夹到 100 避免踩到未定义行为。
 */
const val ANI_SEARCH_MAX_LIMIT = 100

/** 首页推荐单页上限(服务端 total=200, 一次最多给 100)。 */
const val ANI_RECOMMEND_MAX_LIMIT = 100

/**
 * 「最新」聚合默认跨几个季度。
 *
 * 取 3：当季 + 前两季。新番刚开播时当季条目可能只有个位数，跨 3 季既能保证
 * 「有新番就出现在列表里」，又不至于把去年同期的旧番混进来。
 */
const val ANI_LATEST_SEASON_SPAN = 3

/** 追番模块统一返回包装, 便于 UI 侧区分「空」与「失败」。 */
sealed interface AniResult<out T> {
    data class Ok<T>(val value: T) : AniResult<T>
    data class Err(val message: String) : AniResult<Nothing>
}

object AnimekoRepository {

    private val api get() = AnimekoNetwork.api

    // ---------------------------------------------------------------
    // 时间表
    // ---------------------------------------------------------------

    /** 季度列表 (服务端按由新到旧返回)。 */
    suspend fun seasons(): AniResult<List<AniSeasonId>> = call("seasons") {
        // 服务端返回的顺序即「最近的季度在前」, 直接透传。
        api.seasons().list
    }

    /** 某季度番表。 */
    suspend fun season(seasonId: String): AniResult<AniAnimeSchedule> = call("season/$seasonId") {
        api.season(seasonId)
    }

    /** 近期放送 (默认取今天所在的一周), 用于「时间表」视图。 */
    suspend fun airing(daysAhead: Int = 6): AniResult<List<AniAiringDay>> = call("airing") {
        val today = todayIsoDate()
        api.airing(today = today, timeZone = currentTimeZoneId()).list
    }

    // ---------------------------------------------------------------
    // 条目
    // ---------------------------------------------------------------

    /**
     * 搜索条目。
     *
     * @param tags 逗号分隔的 Bangumi 中文标签(AND 语义); 非空时即使 [keyword] 为空
     *             也会按标签浏览。注意服务端要求 `q` 参数必须存在, 空串合法。
     */
    suspend fun search(
        keyword: String,
        limit: Int = 30,
        offset: Int = 0,
        tags: String? = null,
    ): AniResult<List<AniSubjectBrief>> = call("search") {
        api.searchSubjects(
            q = keyword,
            limit = limit.coerceIn(1, ANI_SEARCH_MAX_LIMIT),
            offset = offset.coerceAtLeast(0),
            tags = tags?.takeIf { it.isNotBlank() },
        ).items
    }

    /**
     * 按分类标签浏览条目 —— 番剧首页「分类」页签的数据来源。
     *
     * ★ 走的就是搜索接口, 只是关键词传空串、改用 `tags` 过滤。
     *   实测 /v2/subjects/search?q=&limit=30&offset=0&tags=剧情 可正常翻页。
     */
    suspend fun browseByTags(
        tags: List<String>,
        limit: Int = ANI_BROWSE_PAGE_SIZE,
        offset: Int = 0,
    ): AniResult<List<AniSubjectBrief>> =
        search(keyword = "", limit = limit, offset = offset, tags = tags.joinToString(","))

    /** 条目详情。 */
    suspend fun subject(subjectId: Long): AniResult<AniSubjectDetail> = call("subject/$subjectId") {
        api.subject(subjectId)
    }

    /** 条目角色与声优 (详情页可选区块, 失败不阻塞主内容)。 */
    suspend fun characters(subjectId: Long): AniResult<List<AniRelatedCharacter>> =
        call("characters/$subjectId") {
            api.subjectCharacters(subjectId = subjectId, withActors = true)
        }

    /** 条目制作人员 (详情页可选区块, 失败不阻塞主内容)。 */
    suspend fun staff(subjectId: Long): AniResult<List<AniStaffMember>> =
        call("staff/$subjectId") {
            api.subjectStaff(subjectId = subjectId)
        }

    /**
     * 条目短评 (Bangumi + animeko 聚合)。
     *
     * @param offset 服务端扫描偏移, 按页递增 [limit] 即可。
     */
    suspend fun reviews(
        subjectId: Long,
        limit: Int = ANI_REVIEW_PAGE_SIZE,
        offset: Int = 0,
    ): AniResult<AniReviewPage> = call("reviews/$subjectId") {
        api.subjectReviews(subjectId = subjectId, limit = limit, offset = offset)
    }

    /** 短评是否还有下一页。服务端 total 不可靠, 只看「本页是否满页」。 */
    fun hasMoreReviews(page: AniReviewPage, limit: Int = ANI_REVIEW_PAGE_SIZE): Boolean =
        page.items.size >= limit

    /**
     * ★ 2026-10: 单集吐槽 (Bangumi 吐槽箱聚合)。
     *
     * 与 [reviews] 同源(都在 api.animeko.org), 国内可达稳定。
     * 播放页只做「看」: 展示作者/时间/正文/图片/已有回复, 不做交互。
     */
    suspend fun episodeComments(
        episodeId: Long,
        limit: Int = ANI_REVIEW_PAGE_SIZE,
        offset: Int = 0,
    ): AniResult<AniEpisodeCommentPage> = call("episodeComments/$episodeId") {
        api.episodeComments(episodeId = episodeId, limit = limit, offset = offset)
    }

    // ---------------------------------------------------------------
    // 首页 / 趋势
    // ---------------------------------------------------------------

    /** 首页推荐 (服务端共 200 条)。
     *
     * ★ 早期版本在这里对「单次返回的 20 条」做 `drop(offset).take(limit)`,
     *   于是 offset 一旦超过 20 就永远是空 —— 表现就是「番剧页只有十多个条目,
     *   怎么翻都加载不出更多」。现已改为把 offset/limit 透传给服务端。
     */
    suspend fun recommendations(
        offset: Int = 0,
        limit: Int = ANI_BROWSE_PAGE_SIZE,
    ): AniResult<AniRecommendPage> = call("recommendations") {
        api.recommendations(
            offset = offset.coerceAtLeast(0),
            limit = limit.coerceIn(1, ANI_RECOMMEND_MAX_LIMIT),
        )
    }

    /** 首页推荐是否还有下一页(服务端 total=200, 按已取条数判断)。 */
    fun hasMoreRecommendations(page: AniRecommendPage, fetchedCount: Int): Boolean =
        fetchedCount < page.total && page.items.isNotEmpty()

    // ---------------------------------------------------------------
    // 分类 / 新番 / 热榜 (番剧首页的四个页签)
    // ---------------------------------------------------------------

    /**
     * 当季新番 —— 「新番」页签。
     *
     * ★ 2026-12 改：不再是「只取最新一季原序返回」，而是
     *   ① 并发拉「最近 [ANI_LATEST_SEASON_SPAN] 个季度」的番表（当季 + 前几季，
     *      避免新番刚开播、当季条目还很少时页面空空，也保证「有新番就上来」）；
     *   ② 按 bangumiId 去重（同一部番跨季重复出现时保留 begin 更早的那条）；
     *   ③ 按首播时间 `begin` **从新到旧**排序。
     *   排序在这里做而不是在 UI 层，是因为季度切换、刷新都走同一个入口，
     *   放这里能保证任何路径拿到的都是同一个顺序。
     */
    suspend fun latestSeasonSubjects(): AniResult<List<AniScheduleItem>> =
        call("latest-season") {
            val seasons = api.seasons().list
            if (seasons.isEmpty()) error("没有可用的季度")
            val merged = loadSeasonsSpan(seasons.take(ANI_LATEST_SEASON_SPAN).map { it.id })
            if (merged.isEmpty()) error("季度番表为空")
            sortByBeginDesc(merged)
        }

    /**
     * 季度列表(供「新番」页签做季度切换)。
     *
     * 在最前面插入一个虚拟季度 [ANI_SEASON_ID_LATEST]（显示为「最新」），
     * 它的内容是最近几季的聚合 —— 也就是 App 一进来默认看到的那一屏。
     */
    suspend fun seasonList(): AniResult<List<AniSeasonId>> = call("season-list") {
        val seasons = api.seasons().list
        buildList {
            add(AniSeasonId(year = 0, season = "", id = ANI_SEASON_ID_LATEST))
            addAll(seasons)
        }
    }

    /** 指定季度的番表（按首播时间从新到旧）。 */
    suspend fun seasonSubjects(seasonId: String): AniResult<List<AniScheduleItem>> =
        call("season/$seasonId") {
            if (seasonId == ANI_SEASON_ID_LATEST) {
                val seasons = api.seasons().list
                sortByBeginDesc(
                    loadSeasonsSpan(seasons.take(ANI_LATEST_SEASON_SPAN).map { it.id })
                )
            } else {
                sortByBeginDesc(api.season(seasonId).list)
            }
        }

    /**
     * 并发拉多个季度的番表并摊平。
     *
     * 单季失败不影响其他季（runCatching 兜住），避免一个季度挂了整页空白。
     */
    private suspend fun loadSeasonsSpan(seasonIds: List<String>): List<AniScheduleItem> =
        coroutineScope {
            seasonIds.map { id ->
                async(Dispatchers.IO) {
                    runCatching { api.season(id).list }.getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }

    /**
     * 番表排序 + 去重：首播时间从新到旧。
     *
     * 去重规则：同一 bangumiId 只保留一条；多条里取 begin 最早的
     * （跨季重复时宁可显示首播那一季的日期，而不是重播日期）。
     */
    fun sortByBeginDesc(items: List<AniScheduleItem>): List<AniScheduleItem> {
        if (items.size <= 1) return items
        val deduped = LinkedHashMap<Long, AniScheduleItem>()
        items.forEach { item ->
            val key = if (item.bangumiId > 0L) item.bangumiId else item.name.hashCode().toLong()
            val exist = deduped[key]
            if (exist == null || item.beginMillis < exist.beginMillis) deduped[key] = item
        }
        return deduped.values.sortedWith(
            compareByDescending<AniScheduleItem> { it.beginMillis }.thenBy { it.displayName }
        )
    }

    /** 趋势热榜(实测稳定返回约 24 条)。 */
    suspend fun trends(): AniResult<AniTrends> = call("trends") {
        api.trends()
    }

    // ---------------------------------------------------------------
    // 弹幕 (animeko 的招牌能力, 保留)
    // ---------------------------------------------------------------

    /** 某剧集弹幕。 */
    suspend fun danmaku(episodeId: Long): AniResult<AniDanmaku> = call("danmaku/$episodeId") {
        api.danmaku(episodeId)
    }

    // ---------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------

    private suspend fun <T> call(
        label: String,
        block: suspend () -> T,
    ): AniResult<T> = withContext(Dispatchers.IO) {
        try {
            AniResult.Ok(block())
        } catch (e: Exception) {
            Logger.w(TAG, "请求失败 [$label]: ${e.message}")
            AniResult.Err(e.message ?: "网络请求失败")
        }
    }

    /** 本地日期 yyyy-MM-dd, 服务端 /v1/schedule/airing 需要 today 参数。 */
    private fun todayIsoDate(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return fmt.format(Date())
    }

    /** 当前时区 id, 形如 Asia/Shanghai。 */
    private fun currentTimeZoneId(): String =
        TimeZone.getDefault().id

    /** 取今天往前 [offsetDays] 天的 yyyy-MM-dd。 */
    fun isoDateWithOffset(offsetDays: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, offsetDays)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }
}
