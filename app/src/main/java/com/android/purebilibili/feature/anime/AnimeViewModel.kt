// 文件路径: feature/anime/AnimeViewModel.kt
//
// 「追番」模块 ViewModel。
//
// ★ 数据来源二分为:
//   - 网络: AnimekoRepository (api.animeko.org, 免登录, 不碰 B 站)
//   - 本地: AnimekoLocalRepository (Room: 收藏 / 历史 / 缓存)
package com.android.purebilibili.feature.anime

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.android.purebilibili.core.database.entity.AniFavoriteSubject
import com.android.purebilibili.core.database.entity.AniLocalDanmaku
import com.android.purebilibili.core.database.entity.AniWatchHistory
import com.android.purebilibili.data.model.animeko.AniDanmaku
import com.android.purebilibili.data.model.animeko.AniDanmakuInfo
import com.android.purebilibili.data.model.animeko.AniDanmakuItem
import com.android.purebilibili.data.model.animeko.AniEpisode
import com.android.purebilibili.data.model.animeko.AniMediaSourceKind
import com.android.purebilibili.data.model.animeko.AniRelatedCharacter
import com.android.purebilibili.data.model.animeko.AniReview
import com.android.purebilibili.data.model.animeko.AniStaffMember
import com.android.purebilibili.data.model.animeko.AniSubjectBrief
import com.android.purebilibili.data.model.animeko.AniSubjectDetail
import com.android.purebilibili.data.model.animeko.AniMediaQuery
import com.android.purebilibili.data.repository.AniMediaSearchResult
import com.android.purebilibili.data.repository.AniMediaSourceRepository
import com.android.purebilibili.data.repository.ANI_BROWSE_PAGE_SIZE
import com.android.purebilibili.data.repository.ANI_REVIEW_PAGE_SIZE
import com.android.purebilibili.data.model.animeko.AniEpisodeCommentPage
import com.android.purebilibili.data.repository.AniResult
import com.android.purebilibili.data.repository.AnimekoLocalRepository
import com.android.purebilibili.data.model.animeko.ANI_SEASON_ID_LATEST
import com.android.purebilibili.data.repository.AnimekoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** 番剧首页各页签的单页条数(服务端单页上限 100, 取 30 兼顾首屏速度)。 */
private const val ANI_BROWSE_PAGE_SIZE = 30

/** 本地缓存候选的源 id（与 AniBuiltinSources.ID_LOCAL_CACHE 保持一致）。 */
private const val LOCAL_CACHE_ID = "local_cache"

/**
 * 新番封面预取的条数上限。
 *
 * 「最新」季度 = 最近 3 季聚合(实测约 200+ 条)、已按首播时间倒序,
 * 3 列网格里 120 条 ≈ 40 行, 覆盖常态浏览深度; 再多就是白发请求。
 */
private const val SEASON_COVER_PREFETCH_LIMIT = 120

/**
 * 分类页一次点击最多连翻几页。
 *
 * 服务端一页 30 条里会混入少量异年条目（实测约 7%），若只取一页再过滤，
 * 极端年份可能过滤完只剩个位数。连翻 3 页既能把首屏填满，又不会让点击
 * 有明显的等待感（每页 ~200-400ms）。
 */
private const val ANI_CATEGORY_MAX_PAGES = 3

/** 分类首屏「凑够这么多条就先返回」，不必把 3 页都翻完。 */
private const val ANI_CATEGORY_MIN_ITEMS = 18

/**
 * 分类结果排序：新番优先。
 *
 * 服务端没有排序参数，返回的是相关性顺序；这里按 `airDate` 倒序，
 * 空日期（未定档）排最后，同日期按评分高的在前。
 */
private val CATEGORY_SORT: Comparator<AniSubjectBrief> = Comparator { a, b ->
    val da = a.airDate.take(10)
    val db = b.airDate.take(10)
    when {
        da != db -> when {
            da.isEmpty() -> 1
            db.isEmpty() -> -1
            else -> db.compareTo(da)
        }

        else -> (b.scoreOrNull ?: 0f).compareTo(a.scoreOrNull ?: 0f)
    }
}

/** 搜索结果状态。 */
sealed interface AniSearchState {
    data object Idle : AniSearchState
    data object Loading : AniSearchState
    data class Success(val items: List<AniSubjectBrief>) : AniSearchState
    data class Error(val message: String) : AniSearchState
}

/** 番剧首页「发现」区块的数据。 */
sealed interface AniDiscoverState {
    data object Loading : AniDiscoverState
    data class Success(
        val items: List<AniDiscoverItem>,
        val hasMore: Boolean,
        val isLoadingMore: Boolean = false,
        val error: String? = null,
        /**
         * 下一次翻页要用的服务端 offset。
         *
         * ★ 2026-12: 推荐首屏改为「随机起点」，所以不能再像以前那样用
         *   `items.size` 当 offset（那会让翻页跳回开头附近）。
         */
        val nextOffset: Int = 0,
    ) : AniDiscoverState

    data class Error(val message: String) : AniDiscoverState
}

/** 「热榜」(animeko /v1/trends) 数据。 */
sealed interface AniTrendsState {
    data object Loading : AniTrendsState
    data class Success(val items: List<AniDiscoverItem>) : AniTrendsState
    data class Error(val message: String) : AniTrendsState
}

/**
 * 「分类」页签数据: 年份 + 题材浏览, 可翻页。
 *
 * ★ 2026-12 重构: 原来只有 `tag`（题材）, 服务端又没有排序参数,
 *   导致一进来就是 1990 年代老番占屏。现在改成「年份优先」筛选:
 *   [year] 是当前选中的年份（空串表示不限）, [tag] 是题材（空串表示不限）,
 *   两者以 AND 语义拼给服务端 tags 参数。
 */
sealed interface AniCategoryState {
    data object Idle : AniCategoryState
    data object Loading : AniCategoryState
    data class Success(
        val tag: String,
        val year: String,
        val items: List<AniSubjectBrief>,
        /** 下一次翻页要用的服务端 offset(用原始返回条数推进, 不是过滤后的条数)。 */
        val nextOffset: Int,
        val hasMore: Boolean,
        val isLoadingMore: Boolean = false,
    ) : AniCategoryState

    data class Error(val tag: String, val year: String, val message: String) : AniCategoryState
}

/** 「新番」页签: 季度列表 + 当前选中季度的番表。 */
sealed interface AniSeasonState {
    data object Loading : AniSeasonState
    data class Success(
        val seasons: List<com.android.purebilibili.data.model.animeko.AniSeasonId>,
        val selectedSeasonId: String,
        val items: List<com.android.purebilibili.data.model.animeko.AniScheduleItem>,
        /** 番表条目按 subjectId 去重后的封面缓存(番表接口不带图, 点进详情才有)。 */
    ) : AniSeasonState

    data class Error(val message: String) : AniSeasonState
}

/** 番剧首页卡片的最小展示模型。 */
data class AniDiscoverItem(
    val id: Long,
    val title: String,
    val cover: String,
    val subtitle: String? = null,
)

/** 详情状态。 */
sealed interface AniDetailState {
    data object Loading : AniDetailState
    data class Success(val detail: AniSubjectDetail) : AniDetailState
    data class Error(val message: String) : AniDetailState
}

/** 换源状态。 */
sealed interface AniSourceState {
    data object Idle : AniSourceState
    data object Loading : AniSourceState
    data class Success(val result: AniMediaSearchResult) : AniSourceState
    data class Error(val message: String) : AniSourceState
}

/** 短评区块状态。 */
sealed interface AniReviewsState {
    data object Idle : AniReviewsState
    data object Loading : AniReviewsState

    data class Success(
        val items: List<AniReview>,
        val hasMore: Boolean,
        val isLoadingMore: Boolean = false,
    ) : AniReviewsState

    data class Error(val message: String) : AniReviewsState
}

class AnimeViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext get() = getApplication<Application>()

    /**
     * 追番播放器实例。
     *
     * ★ 放在 ViewModel 里而不是 remember{}: 全屏旋转会触发 Activity 重建,
     *   remember 的播放器会连着播放状态一起丢掉 —— 表现就是「一点全屏就黑屏」。
     *   ViewModel 横跨配置变化存活, 转屏后继续无缝播。
     */
    val exoPlayer: androidx.media3.exoplayer.ExoPlayer by lazy {
        val renderersFactory = androidx.media3.exoplayer.DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(
                AniMediaCodecSelector(AniSettingsStore.snapshot(appContext).hardwareDecodePreferred)
            )
        androidx.media3.exoplayer.ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                    androidx.media3.datasource.DefaultDataSource.Factory(
                        appContext,
                        androidx.media3.datasource.DefaultHttpDataSource.Factory()
                            .setUserAgent(ANI_PLAYER_UA)
                            .setAllowCrossProtocolRedirects(true)
                            .setConnectTimeoutMs(15_000)
                            .setReadTimeoutMs(20_000)
                    )
                )
            )
            .build()
            // playWhenReady 交给页面控制: 画面就绪后再播, 避免「只有声音没画面」
            .apply { playWhenReady = false }
    }

    /** 与播放器同生命周期的 UA 常量。 */
    private companion object {
        const val ANI_PLAYER_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }

    // -----------------------------------------------------------------
    // 本地数据 (Room)
    // -----------------------------------------------------------------

    /** 本地追番收藏。 */
    val favorites: StateFlow<List<AniFavoriteSubject>> =
        AnimekoLocalRepository.observeFavorites(appContext)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 本地追番历史。 */
    val history: StateFlow<List<AniWatchHistory>> =
        AnimekoLocalRepository.observeHistory(appContext)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // -----------------------------------------------------------------
    // 搜索 (animeko 自己的搜索, 与 B 站无关)
    // -----------------------------------------------------------------

    private val _searchState = MutableStateFlow<AniSearchState>(AniSearchState.Idle)
    val searchState: StateFlow<AniSearchState> = _searchState.asStateFlow()

    private var searchJob: kotlinx.coroutines.Job? = null

    /**
     * 用 animeko 的规则搜索番剧。
     *
     * 走 /v2/subjects/search?q=..., 完全走 animeko 数据源。
     * 请求条数取「番剧设置 → 搜索结果数量」（AniSettingsStore，与主设置无关）。
     */
    fun search(keyword: String) {
        val q = keyword.trim()
        searchJob?.cancel()
        if (q.isEmpty()) {
            _searchState.value = AniSearchState.Idle
            return
        }
        val limit = AniSettingsStore.snapshot(appContext).searchResultLimit
        searchJob = viewModelScope.launch {
            _searchState.value = AniSearchState.Loading
            when (val r = AnimekoRepository.search(q, limit = limit)) {
                is AniResult.Ok -> _searchState.value = AniSearchState.Success(r.value)
                is AniResult.Err -> _searchState.value = AniSearchState.Error(r.message)
            }
        }
    }

    /** 清空搜索态, 回到「我的追番」列表。 */
    fun clearSearch() {
        searchJob?.cancel()
        _searchState.value = AniSearchState.Idle
    }

    // -----------------------------------------------------------------
    // 番剧首页 (发现 / 热榜 / 分类 / 新番)
    // -----------------------------------------------------------------

    private val _discoverState = MutableStateFlow<AniDiscoverState>(AniDiscoverState.Loading)
    val discoverState: StateFlow<AniDiscoverState> = _discoverState.asStateFlow()

    private val _trendsState = MutableStateFlow<AniTrendsState>(AniTrendsState.Loading)
    val trendsState: StateFlow<AniTrendsState> = _trendsState.asStateFlow()

    private val _categoryState = MutableStateFlow<AniCategoryState>(AniCategoryState.Idle)
    val categoryState: StateFlow<AniCategoryState> = _categoryState.asStateFlow()

    private val _seasonState = MutableStateFlow<AniSeasonState>(AniSeasonState.Loading)
    val seasonState: StateFlow<AniSeasonState> = _seasonState.asStateFlow()

    private var discoverJob: kotlinx.coroutines.Job? = null
    private var discoverMoreJob: kotlinx.coroutines.Job? = null
    private var trendsJob: kotlinx.coroutines.Job? = null
    private var categoryJob: kotlinx.coroutines.Job? = null
    private var categoryMoreJob: kotlinx.coroutines.Job? = null
    private var seasonJob: kotlinx.coroutines.Job? = null

    /**
     * 本进程内是否已经随机换过推荐。
     *
     * 进程生命周期 = 一次「打开 App」。ViewModel 随 Activity 存活，
     * 所以这个标记天然实现「每次开 App 换一批、同一次使用内不重复请求」。
     */
    private var discoverRandomized = false

    /**
     * 首次进入番剧首页时懒加载 —— **每次打开 App 换一批**。
     *
     * ★ 2026-12: 旧实现是「已有 Success 就直接 return」，于是同一进程里
     *   推荐页永远停在第一次拉到的那 30 条，用户每次开 App 看到的都一样。
     *   现在: 本进程（= 本次打开 App）还没随机过就随机换一批；
     *   已经换过则复用缓存, 避免来回切页签反复请求。
     */
    fun ensureDiscoverLoaded() {
        if (_discoverState.value is AniDiscoverState.Success && discoverRandomized) return
        reloadDiscover()
    }

    fun ensureTrendsLoaded() {
        if (_trendsState.value is AniTrendsState.Success) return
        reloadTrends()
    }

    fun ensureSeasonLoaded() {
        if (_seasonState.value is AniSeasonState.Success) return
        reloadSeason()
    }

    /**
     * 拉取番剧首页「推荐」首屏 —— **随机起点**。
     *
     * 服务端 `/v2/home/recommendations` 共 200 条且支持任意 offset,
     * 但它是固定顺序（offset=0 永远是同一部）。为了「每次打开都不一样」,
     * 这里在 [0, total - limit] 里随机取一个 30 对齐的起点,
     * 再向后取满一页, 不够就从头补 —— 保证每次首屏都是不同的一批。
     */
    fun reloadDiscover() {
        discoverJob?.cancel()
        discoverMoreJob?.cancel()
        discoverJob = viewModelScope.launch {
            _discoverState.value = AniDiscoverState.Loading
            val limit = ANI_BROWSE_PAGE_SIZE

            // 先探一次总数, 用来决定随机上限(失败就退回 0 起点, 不阻塞首屏)
            val total = when (val probe = AnimekoRepository.recommendations(offset = 0, limit = 1)) {
                is AniResult.Ok -> probe.value.total
                is AniResult.Err -> 0
            }
            val maxStart = ((total - limit).coerceAtLeast(0) / limit) * limit
            val startOffset = if (maxStart > 0) {
                (kotlin.random.Random.nextInt(maxStart / limit + 1)) * limit
            } else {
                0
            }

            when (val r = AnimekoRepository.recommendations(offset = startOffset, limit = limit)) {
                is AniResult.Ok -> {
                    var items = r.value.items.toDiscoverItems()
                    var next = startOffset + r.value.items.size
                    // 起点靠后时尾部可能不满一页, 从头补, 避免首屏稀稀拉拉
                    if (items.size < limit && startOffset > 0) {
                        when (val head = AnimekoRepository.recommendations(offset = 0, limit = limit)) {
                            is AniResult.Ok -> {
                                items = (items + head.value.items.toDiscoverItems()).distinctBy { it.id }
                                next = head.value.items.size
                            }

                            is AniResult.Err -> Unit
                        }
                    }
                    discoverRandomized = true
                    _discoverState.value = if (items.isEmpty()) {
                        AniDiscoverState.Error("暂无推荐内容")
                    } else {
                        AniDiscoverState.Success(
                            items = items,
                            hasMore = AnimekoRepository.hasMoreRecommendations(r.value, items.size),
                            nextOffset = next,
                        )
                    }
                }

                is AniResult.Err -> _discoverState.value = AniDiscoverState.Error(r.message)
            }
        }
    }

    /** 「推荐」加载下一页。 */
    fun loadMoreDiscover() {
        val current = _discoverState.value
        if (current !is AniDiscoverState.Success || current.isLoadingMore || !current.hasMore) return
        discoverMoreJob?.cancel()
        discoverMoreJob = viewModelScope.launch {
            _discoverState.value = current.copy(isLoadingMore = true)
            when (val r = AnimekoRepository.recommendations(
                offset = current.nextOffset,
                limit = ANI_BROWSE_PAGE_SIZE,
            )) {
                is AniResult.Ok -> {
                    val fresh = r.value.items.toDiscoverItems()
                    val merged = (current.items + fresh).distinctBy { it.id }
                    _discoverState.value = AniDiscoverState.Success(
                        items = merged,
                        hasMore = AnimekoRepository.hasMoreRecommendations(r.value, merged.size),
                        nextOffset = current.nextOffset + r.value.items.size,
                    )
                }

                is AniResult.Err -> {
                    // 翻页失败保留已有内容, 把错误挂到状态上让 UI 提示
                    (_discoverState.value as? AniDiscoverState.Success)?.let { keep ->
                        _discoverState.value = keep.copy(isLoadingMore = false, error = r.message)
                    }
                }
            }
        }
    }

    private fun List<com.android.purebilibili.data.model.animeko.AniRecommendItem>.toDiscoverItems():
        List<AniDiscoverItem> = map { item ->
            AniDiscoverItem(
                id = item.subjectId,
                title = item.displayName,
                cover = item.imageUrl,
                subtitle = item.desc1.takeIf { it.isNotBlank() },
            )
        }.filter { it.id > 0L && it.title.isNotBlank() }

    // ---- 热榜 ----

    fun reloadTrends() {
        trendsJob?.cancel()
        trendsJob = viewModelScope.launch {
            _trendsState.value = AniTrendsState.Loading
            when (val r = AnimekoRepository.trends()) {
                is AniResult.Ok -> {
                    val items = r.value.trendingSubjects.map {
                        AniDiscoverItem(
                            id = it.bangumiId,
                            title = it.nameCn.ifBlank { "未知条目" },
                            cover = it.imageLarge,
                            subtitle = null,
                        )
                    }.filter { it.id > 0L }
                    _trendsState.value = if (items.isEmpty()) {
                        AniTrendsState.Error("热榜暂无内容")
                    } else {
                        AniTrendsState.Success(items)
                    }
                }

                is AniResult.Err -> _trendsState.value = AniTrendsState.Error(r.message)
            }
        }
    }

    // ---- 分类 ----

    /**
     * 选中某个分类并加载首页。
     *
     * @param tag  题材标签, 空串表示不限。
     * @param year 年份(如 "2026"), 空串表示不限。默认由 UI 传入「今年」。
     *
     * ★ 2026-12 重构点: 旧实现只认题材标签, 而服务端**没有排序参数**
     *   (sortBy 只接受 RELEVANCE, 实测其它枚举值全部 400), 于是「剧情」这类
     *   大标签返回的第一屏被 1990 年代老番占据, 新番埋到几十页之后。
     *   现在改成「年份优先」: 年份与题材都拼进 tags(AND 语义), 再在客户端
     *   按 airDate 精确过滤掉服务端混进来的异年条目(实测约 7%),
     *   并按播出日期倒序排, 保证第一屏就是最新的一批。
     */
    fun selectCategory(tag: String, year: String) {
        categoryJob?.cancel()
        categoryMoreJob?.cancel()
        _categoryState.value = AniCategoryState.Loading
        categoryJob = viewModelScope.launch {
            when (val r = loadCategoryPage(tag = tag, year = year, startOffset = 0)) {
                is AniResult.Ok -> _categoryState.value = AniCategoryState.Success(
                    tag = tag,
                    year = year,
                    items = r.value.items,
                    nextOffset = r.value.nextOffset,
                    hasMore = r.value.hasMore,
                )

                is AniResult.Err -> _categoryState.value =
                    AniCategoryState.Error(tag, year, r.message)
            }
        }
    }

    /** 分类加载下一页。 */
    fun loadMoreCategory() {
        val current = _categoryState.value
        if (current !is AniCategoryState.Success || current.isLoadingMore || !current.hasMore) return
        categoryMoreJob?.cancel()
        categoryMoreJob = viewModelScope.launch {
            _categoryState.value = current.copy(isLoadingMore = true)
            when (val r = loadCategoryPage(
                tag = current.tag,
                year = current.year,
                startOffset = current.nextOffset,
            )) {
                is AniResult.Ok -> {
                    val merged = (current.items + r.value.items).distinctBy { it.id }
                        .sortedWith(CATEGORY_SORT)
                    _categoryState.value = AniCategoryState.Success(
                        tag = current.tag,
                        year = current.year,
                        items = merged,
                        nextOffset = r.value.nextOffset,
                        hasMore = r.value.hasMore,
                    )
                }

                is AniResult.Err -> _categoryState.value =
                    current.copy(isLoadingMore = false)
            }
        }
    }

    /** 一次分类查询的结果(已过滤 + 已排序)。 */
    private data class CategoryPage(
        val items: List<AniSubjectBrief>,
        val nextOffset: Int,
        val hasMore: Boolean,
    )

    /**
     * 拉一页分类数据。
     *
     * 服务端单页 30 条里常混着异年条目, 只取一页可能过滤完剩不下几个,
     * 所以这里最多连翻 [ANI_CATEGORY_MAX_PAGES] 页, 凑够 [ANI_CATEGORY_MIN_ITEMS]
     * 或有数据就先返回 —— 用户看到的是「一屏有内容」而不是空白。
     *
     * [nextOffset] 用**服务端原始条数**推进, 不能用过滤后的条数, 否则会漏页。
     */
    private suspend fun loadCategoryPage(
        tag: String,
        year: String,
        startOffset: Int,
        minItems: Int = ANI_CATEGORY_MIN_ITEMS,
    ): AniResult<CategoryPage> {
        val tags = buildList {
            if (year.isNotBlank()) add(year)
            if (tag.isNotBlank()) add(tag)
        }
        if (tags.isEmpty()) return AniResult.Err("「全部年份」需要先选一个题材")

        var offset = startOffset
        var hasMore = true
        val acc = mutableListOf<AniSubjectBrief>()

        repeat(ANI_CATEGORY_MAX_PAGES) {
            val page = when (val r = AnimekoRepository.browseByTags(tags, offset = offset)) {
                is AniResult.Ok -> r.value
                is AniResult.Err -> {
                    return if (acc.isEmpty()) {
                        AniResult.Err(r.message)
                    } else {
                        AniResult.Ok(CategoryPage(acc.sortedWith(CATEGORY_SORT), offset, hasMore))
                    }
                }
            }
            offset += page.size
            hasMore = page.size >= ANI_BROWSE_PAGE_SIZE
            acc += page.filter { year.isBlank() || it.yearLabel == year }
            if (acc.size >= minItems || !hasMore) {
                return AniResult.Ok(CategoryPage(acc.sortedWith(CATEGORY_SORT), offset, hasMore))
            }
        }
        return AniResult.Ok(CategoryPage(acc.sortedWith(CATEGORY_SORT), offset, hasMore))
    }

    // ---- 新番 ----

    fun reloadSeason() {
        seasonJob?.cancel()
        seasonJob = viewModelScope.launch {
            _seasonState.value = AniSeasonState.Loading
            when (val r = AnimekoRepository.latestSeasonSubjects()) {
                is AniResult.Ok -> {
                    val seasons = when (val s = AnimekoRepository.seasonList()) {
                        is AniResult.Ok -> s.value
                        is AniResult.Err -> emptyList()
                    }
                    // 「最新」是 seasonList() 插在最前面的虚拟季度, 内容 = 最近几季聚合
                    val newest = seasons.firstOrNull { it.id == ANI_SEASON_ID_LATEST }?.id
                        ?: seasons.firstOrNull()?.id
                    _seasonState.value = AniSeasonState.Success(
                        seasons = seasons,
                        selectedSeasonId = newest.orEmpty(),
                        items = r.value,
                    )
                }

                is AniResult.Err -> _seasonState.value = AniSeasonState.Error(r.message)
            }
        }
    }

    // 新番番表条目没有封面字段, 按 bangumiId 异步拉详情补齐(结果缓存)
    private val _seasonCoverCache = MutableStateFlow<Map<Long, String>>(emptyMap())
    val seasonCoverCache: StateFlow<Map<Long, String>> = _seasonCoverCache.asStateFlow()

    /**
     * 为番表条目并发拉取封面(去重, 已缓存的跳过; 8 路并发, 避免串行拉取过慢)。
     *
     * ★ 2026-12: 上限从 60 提到 [SEASON_COVER_PREFETCH_LIMIT]。
     *   原因:「最新」季度现在是最近 3 季的聚合(约 200+ 条), 且已按首播时间倒序,
     *   用户先看到的就是排在最前面的新番; 60 条在 3 列网格里只有 20 行,
     *   往下滑两屏就没封面了。120 条 ≈ 40 行, 足够覆盖常态浏览深度,
     *   再多就是白发请求(每条都要打一次 /v2/subjects/{id})。
     */
    fun ensureSeasonCovers(items: List<com.android.purebilibili.data.model.animeko.AniScheduleItem>) {
        val missing = items.map { it.bangumiId }
            .distinct()
            .filter { it > 0L && _seasonCoverCache.value[it] == null }
        if (missing.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(8)
            missing.take(SEASON_COVER_PREFETCH_LIMIT).map { sid ->
                launch {
                    semaphore.withPermit {
                        when (val r = AnimekoRepository.subject(sid)) {
                            is AniResult.Ok -> {
                                _seasonCoverCache.value = _seasonCoverCache.value + (sid to r.value.cover)
                            }

                            is AniResult.Err -> {
                                _seasonCoverCache.value = _seasonCoverCache.value + (sid to "")
                            }
                        }
                    }
                }
            }.joinAll()
        }
    }

    /** 切换季度。 */
    fun selectSeason(seasonId: String) {
        val current = _seasonState.value
        if (current is AniSeasonState.Success && current.selectedSeasonId == seasonId) return
        seasonJob?.cancel()
        _seasonState.value = AniSeasonState.Loading
        seasonJob = viewModelScope.launch {
            when (val r = AnimekoRepository.seasonSubjects(seasonId)) {
                is AniResult.Ok -> _seasonState.value = AniSeasonState.Success(
                    seasons = (current as? AniSeasonState.Success)?.seasons.orEmpty(),
                    selectedSeasonId = seasonId,
                    items = r.value,
                )

                is AniResult.Err -> _seasonState.value =
                    AniSeasonState.Error(r.message)
            }
        }
    }

    // -----------------------------------------------------------------
    // 详情
    // -----------------------------------------------------------------

    private val _detailState = MutableStateFlow<AniDetailState>(AniDetailState.Loading)
    val detailState: StateFlow<AniDetailState> = _detailState.asStateFlow()

    private val _characters = MutableStateFlow<List<AniRelatedCharacter>>(emptyList())
    val characters: StateFlow<List<AniRelatedCharacter>> = _characters.asStateFlow()

    private val _staff = MutableStateFlow<List<AniStaffMember>>(emptyList())
    val staff: StateFlow<List<AniStaffMember>> = _staff.asStateFlow()

    /** 短评分页状态。 */
    private val _reviews = MutableStateFlow<AniReviewsState>(AniReviewsState.Idle)
    val reviews: StateFlow<AniReviewsState> = _reviews.asStateFlow()

    private val _isFavorite = MutableStateFlow(false)
    val isFavorite: StateFlow<Boolean> = _isFavorite.asStateFlow()

    private var detailJob: kotlinx.coroutines.Job? = null
    private var reviewsJob: kotlinx.coroutines.Job? = null

    // ---------------------------------------------------------------
    // ★ 2026-10: 播放页「本集吐槽」(Bangumi 单集吐槽箱)
    //
    // 与上面的 reviews(条目级短评)是两回事:
    //   - reviews         : 整部番的短评, 显示在**详情页**(原有);
    //   - episodeComments : 当前正在播的**这一集**的吐槽, 显示在**播放页**(新增)。
    // 请求条数与详情页保持一致(同为 BGM_EP_COMMENT_PAGE_SIZE = 20)。
    // ---------------------------------------------------------------
    private val _episodeComments =
        MutableStateFlow<BangumiEpisodeCommentState>(BangumiEpisodeCommentState.Idle)
    val episodeComments: StateFlow<BangumiEpisodeCommentState> =
        _episodeComments.asStateFlow()

    private var episodeCommentsJob: kotlinx.coroutines.Job? = null

    /** 已请求过的 episodeId，用于避免同一集重复请求。 */
    private var episodeCommentsKey: Long? = null

    /**
     * 加载某一集的吐槽。
     *
     * @param episodeId animeko 的剧集 id(即 detail.episodes 里的 episodeId)
     * @param force true = 忽略去重强制重载(重试按钮用)
     */
    fun loadEpisodeComments(episodeId: Long, force: Boolean = false) {
        if (episodeId <= 0L) return
        episodeCommentsJob?.cancel()
        if (!force && episodeCommentsKey == episodeId &&
            _episodeComments.value is BangumiEpisodeCommentState.Success
        ) {
            return
        }
        episodeCommentsKey = episodeId
        episodeCommentsJob = viewModelScope.launch {
            _episodeComments.value = BangumiEpisodeCommentState.Loading
            when (val r = AnimekoRepository.episodeComments(
                episodeId = episodeId,
                limit = ANI_REVIEW_PAGE_SIZE,   // 与详情页短评条数一致
            )) {
                is AniResult.Ok -> _episodeComments.value =
                    BangumiEpisodeCommentState.Success(r.value)
                is AniResult.Err -> _episodeComments.value =
                    BangumiEpisodeCommentState.Error(r.message)
            }
        }
    }

    /** 重试当前集吐槽。 */
    fun retryEpisodeComments(episodeId: Long) {
        loadEpisodeComments(episodeId, force = true)
    }

    /** 离开播放页时清空，避免残留上一部番的吐槽。 */
    fun resetEpisodeComments() {
        episodeCommentsJob?.cancel()
        episodeCommentsKey = null
        _episodeComments.value = BangumiEpisodeCommentState.Idle
    }

    fun loadDetail(subjectId: Long) {
        detailJob?.cancel()
        reviewsJob?.cancel()
        detailJob = viewModelScope.launch {
            _detailState.value = AniDetailState.Loading
            _characters.value = emptyList()
            _staff.value = emptyList()
            _reviews.value = AniReviewsState.Idle
            _isFavorite.value = AnimekoLocalRepository.isFavorite(appContext, subjectId)
            // 角色 / 制作人员 / 短评三个区块的开关都来自番剧设置（仅作用于番剧页）
            val aniSettings = AniSettingsStore.snapshot(appContext)
            val wantCharacters = aniSettings.autoLoadCharacters
            val wantStaff = wantCharacters && aniSettings.showStaff
            val wantReviews = aniSettings.showReviews
            when (val r = AnimekoRepository.subject(subjectId)) {
                is AniResult.Ok -> _detailState.value = AniDetailState.Success(r.value)
                is AniResult.Err -> _detailState.value = AniDetailState.Error(r.message)
            }
            // 角色列表是可选区块, 失败不覆盖主内容
            if (wantCharacters) {
                when (val c = AnimekoRepository.characters(subjectId)) {
                    is AniResult.Ok -> _characters.value = c.value
                    is AniResult.Err -> Unit
                }
            }
            if (wantStaff) {
                when (val s = AnimekoRepository.staff(subjectId)) {
                    is AniResult.Ok -> _staff.value = s.value
                    is AniResult.Err -> Unit
                }
            }
            // 短评同样可选, 失败只影响区块自身
            if (wantReviews) {
                loadReviewsInternal(subjectId, append = false)
            } else {
                _reviews.value = AniReviewsState.Idle
            }
        }
    }

    /** 重新加载详情（含短评），用于详情页「评论」区块的重试。 */
    fun reloadDetail(subjectId: Long) {
        if (detailJob?.isActive == true) return
        loadDetail(subjectId)
    }

    // -----------------------------------------------------------------
    // 短评 (Bangumi + animeko 聚合)
    // -----------------------------------------------------------------

    /** 已加载到第几页（用于 offset 计算）。 */
    private var reviewsLoadedPage = 0

    private suspend fun loadReviewsInternal(subjectId: Long, append: Boolean) {
        if (!append) {
            reviewsLoadedPage = 0
            _reviews.value = AniReviewsState.Loading
        } else {
            val current = _reviews.value
            if (current !is AniReviewsState.Success || current.isLoadingMore || !current.hasMore) return
            _reviews.value = current.copy(isLoadingMore = true)
        }
        val offset = if (append) reviewsLoadedPage * ANI_REVIEW_PAGE_SIZE else 0
        when (val r = AnimekoRepository.reviews(subjectId = subjectId, offset = offset)) {
            is AniResult.Ok -> {
                reviewsLoadedPage += 1
                val hasMore = AnimekoRepository.hasMoreReviews(r.value)
                val merged = if (append) {
                    val prev = (_reviews.value as? AniReviewsState.Success)?.items.orEmpty()
                    prev + r.value.items
                } else {
                    r.value.items
                }
                _reviews.value = AniReviewsState.Success(
                    items = merged,
                    hasMore = hasMore,
                    isLoadingMore = false,
                )
            }

            is AniResult.Err -> {
                _reviews.value = if (append) {
                    // 加载更多失败: 保留已有内容, 只结束 loading 态
                    (_reviews.value as? AniReviewsState.Success)
                        ?.copy(isLoadingMore = false)
                        ?: AniReviewsState.Error(r.message)
                } else {
                    AniReviewsState.Error(r.message)
                }
            }
        }
    }

    /** 加载下一页短评。 */
    fun loadMoreReviews(subjectId: Long) {
        reviewsJob?.cancel()
        reviewsJob = viewModelScope.launch {
            loadReviewsInternal(subjectId, append = true)
        }
    }

    /** 重试首屏短评。 */
    fun retryReviews(subjectId: Long) {
        reviewsJob?.cancel()
        reviewsJob = viewModelScope.launch {
            loadReviewsInternal(subjectId, append = false)
        }
    }

    /** 读取某一话上次的播放进度（「记住播放进度」开启时用于续播）。 */
    suspend fun resumePositionFor(episodeId: Long): Long = withContext(Dispatchers.IO) {
        val settings = AniSettingsStore.snapshot(appContext)
        if (!settings.rememberPlaybackPosition || !settings.recordWatchHistory) {
            return@withContext 0L
        }
        AnimekoLocalRepository.historyForEpisode(appContext, episodeId)?.positionMillis ?: 0L
    }

    /** 本地收藏 / 取消收藏 (不联网)。 */
    fun toggleFavorite(detail: AniSubjectDetail) {
        viewModelScope.launch {
            val nowFav = AnimekoLocalRepository.toggleFavorite(appContext, detail)
            _isFavorite.value = nowFav
        }
    }

    // -----------------------------------------------------------------
    // 换源
    // -----------------------------------------------------------------

    private val _sourceState = MutableStateFlow<AniSourceState>(AniSourceState.Idle)
    val sourceState: StateFlow<AniSourceState> = _sourceState.asStateFlow()

    private var sourceJob: kotlinx.coroutines.Job? = null

    /** 「下载」面板的 BT/磁力源检索状态。 */
    private val _downloadSourceState = MutableStateFlow<AniSourceState>(AniSourceState.Idle)
    val downloadSourceState: StateFlow<AniSourceState> = _downloadSourceState.asStateFlow()

    private var downloadSourceJob: kotlinx.coroutines.Job? = null

    /** 用户是否主动检索过 BT/磁力源 —— 换集时据此决定「自动重搜」还是「回到 Idle」。 */
    private var downloadSourceRequested = false

    /**
     * 磁力面板选定的下载源 id; null = 全部源。
     * ★ 需求: 允许「只在这一个源里搜」, 避免多源结果混在一起难挑。
     */
    private val _downloadSourceId = MutableStateFlow<String?>(null)
    val downloadSourceId: StateFlow<String?> = _downloadSourceId.asStateFlow()

    /**
     * 是否「整部番剧搜全部集数」。
     * ★ 需求: 选定源后一次把这部番在该源里的所有集数都列出来, 而不是只搜当前集。
     */
    private val _downloadAllEpisodes = MutableStateFlow(false)
    val downloadAllEpisodes: StateFlow<Boolean> = _downloadAllEpisodes.asStateFlow()

    /** 选源: 立即按新源重搜(若此前已经搜过)。 */
    fun selectDownloadSource(id: String?) {
        if (_downloadSourceId.value == id) return
        _downloadSourceId.value = id
        reloadDownloadSourcesIfRequested()
    }

    /** 切换「只搜当前集 / 搜全部集数」: 立即按新模式重搜(若此前已经搜过)。 */
    fun setDownloadAllEpisodes(all: Boolean) {
        if (_downloadAllEpisodes.value == all) return
        _downloadAllEpisodes.value = all
        reloadDownloadSourcesIfRequested()
    }

    /** 换集时用最新的一集重新检索(只在需要时触发, 见调用处)。 */
    private fun reloadDownloadSourcesIfRequested() {
        val query = pendingDownloadQuery ?: return
        if (downloadSourceRequested) loadDownloadSources(query)
    }

    /** 最近一次检索用的 query —— 换集/换源后重搜都基于它换掉集数或源。 */
    private var pendingDownloadQuery: AniMediaQuery? = null

    /**
     * 为某一话检索可用的媒体源 (换源面板的数据来源)。
     *
     * ★ 应用户要求: 播放时默认**只搜在线源**(m3u8/mp4 直链),
     *   BT/磁力源在「下载」面板里单独检索 —— 避免换源列表被一堆
     *   播不了的种子刷屏。
     *
     * ★ 2026-10 开播提速(核心改动): 改为**流式收集** ——
     *   1. 本地缓存(已下载本集)立即上屏, 秒开;
     *   2. 其余在线源并发检索, **任何一个源返回就立刻更新**,
     *      播放器拿到首个可播候选即开播, 不再等最慢的源;
     *   3. 后续源的结果继续累积进换源面板, 供手动换源/切画质。
     */
    fun loadMediaSources(query: AniMediaQuery, onlySourceId: String? = null) {
        sourceJob?.cancel()
        sourceJob = viewModelScope.launch {
            _sourceState.value = AniSourceState.Loading
            val preferred = AniSourcePreference.getPreferred(appContext)

            // 1) 本地缓存: 不等网络, 立即给出候选(交给播放器优先播)
            val localCandidate = buildLocalCacheCandidate(query)
            if (localCandidate != null) {
                _sourceState.value = AniSourceState.Success(
                    AniMediaSearchResult(candidates = listOf(localCandidate))
                )
            }

            val rank: (String) -> Int = { id ->
                preferred.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }
            }
            fun merge(partial: AniMediaSearchResult): AniMediaSearchResult {
                val ordered = if (preferred.isNotEmpty()) {
                    AniMediaSearchResult(
                        candidates = partial.candidates.sortedBy { c -> rank(c.sourceId) },
                        sourceStatus = partial.sourceStatus,
                    )
                } else {
                    partial
                }
                return if (localCandidate != null && ordered.candidates.none { it.sourceId == LOCAL_CACHE_ID }) {
                    AniMediaSearchResult(
                        candidates = listOf(localCandidate) + ordered.candidates,
                        sourceStatus = ordered.sourceStatus,
                    )
                } else {
                    ordered
                }
            }

            val enabledIds = onlySourceId?.let { setOf(it) }
                ?: preferred.toSet().takeIf { it.isNotEmpty() }
                ?: com.android.purebilibili.data.model.animeko.AniBuiltinSources.defaultEnabledIds

            var anyCandidate = localCandidate != null
            AniMediaSourceRepository.searchStream(
                query,
                enabledIds = enabledIds,
                kinds = setOf(AniMediaSourceKind.ONLINE),
            ).collect { partial ->
                if (partial.candidates.isNotEmpty()) anyCandidate = true
                _sourceState.value = AniSourceState.Success(merge(partial))
            }

            // 2) 优先源一个都没命中 -> 回退全量搜索(仅在未指定单源时)
            if (onlySourceId == null && preferred.isNotEmpty() && !anyCandidate) {
                AniMediaSourceRepository.searchStream(
                    query,
                    kinds = setOf(AniMediaSourceKind.ONLINE),
                ).collect { partial ->
                    _sourceState.value = AniSourceState.Success(merge(partial))
                }
            }
        }
    }

    /** 构造「本地缓存」候选（已下载本集时用，供播放器优先播放）。 */
    private suspend fun buildLocalCacheCandidate(
        query: AniMediaQuery,
    ): com.android.purebilibili.data.model.animeko.AniMediaCandidate? {
        if (query.episodeId <= 0L) return null
        val cached = AnimekoLocalRepository.cacheForEpisode(appContext, query.episodeId) ?: return null
        val path = cached.filePath?.takeIf { p ->
            p.startsWith("content://") || p.startsWith("file://") || java.io.File(p).isFile
        } ?: return null
        return com.android.purebilibili.data.model.animeko.AniMediaCandidate(
            sourceId = LOCAL_CACHE_ID,
            sourceName = "本地缓存",
            kind = AniMediaSourceKind.LOCAL.name,
            url = if (path.startsWith("content://")) path else "file://" + path,
            title = cached.subjectName.ifBlank { "已缓存本集" },
            quality = "离线",
            subtitleGroup = "本机",
            sizeBytes = cached.fileSizeBytes,
        )
    }

    /** 「下载」面板: 检索 BT/磁力源(蜜柑 RSS 等)。 */
    fun loadDownloadSources(query: AniMediaQuery) {
        downloadSourceRequested = true
        pendingDownloadQuery = query
        val sourceId = _downloadSourceId.value
        val allEpisodes = _downloadAllEpisodes.value
        downloadSourceJob?.cancel()
        downloadSourceJob = viewModelScope.launch {
            _downloadSourceState.value = AniSourceState.Loading
            val result = AniMediaSourceRepository.searchDownloadSources(
                query = query,
                sourceId = sourceId,
                allEpisodes = allEpisodes,
            )
            _downloadSourceState.value = AniSourceState.Success(result)
        }
    }

    /**
     * 换集时同步磁力面板状态。
     *
     * ★ bug 修复: 之前换集只重置了在线源([resetMediaSources]), 磁力面板的状态
     *   既没人清也没人重搜 —— 切到下一集后面板里仍是上一集的资源, 用户会误以为
     *   「这就是本集的资源」。
     *
     * 规则:
     *  - 「搜全部集数」模式  → 结果本来就覆盖整部番, 换集不需要动
     *  - 面板正开着        → 按新集自动重搜
     *  - 面板没开着        → 回到 Idle(不白跑请求), 下次打开点搜索自然搜新一集
     */
    fun onEpisodeChangedForDownloadSources(query: AniMediaQuery, panelVisible: Boolean) {
        val previous = pendingDownloadQuery
        pendingDownloadQuery = query
        if (_downloadAllEpisodes.value) {
            // 「全部集数」结果本来就覆盖整部番, 换集不用重搜;
            // 但换成**另一部番剧**时必须清掉, 否则挂着上一部番的资源
            if (previous != null && previous.bangumiId != query.bangumiId) {
                downloadSourceRequested = false
                _downloadSourceState.value = AniSourceState.Idle
            }
            return
        }
        downloadSourceJob?.cancel()
        if (panelVisible && downloadSourceRequested) {
            loadDownloadSources(query)
        } else {
            downloadSourceRequested = false
            _downloadSourceState.value = AniSourceState.Idle
        }
    }

    fun resetMediaSources() {
        sourceJob?.cancel()
        _sourceState.value = AniSourceState.Idle
    }

    // -----------------------------------------------------------------
    // 弹幕
    // -----------------------------------------------------------------

    private val _danmaku = MutableStateFlow<AniDanmaku?>(null)
    val danmaku: StateFlow<AniDanmaku?> = _danmaku.asStateFlow()

    /** 本地弹幕(用户发出的), 单独一份流便于 UI 提示「已发出」。 */
    private val _localDanmaku = MutableStateFlow<List<AniDanmakuItem>>(emptyList())
    val localDanmaku: StateFlow<List<AniDanmakuItem>> = _localDanmaku.asStateFlow()

    private var danmakuJob: kotlinx.coroutines.Job? = null

    /** 拉取某话弹幕 (animeko 弹幕源) + 合并本机历史弹幕, 免登录。 */
    fun loadDanmaku(episodeId: Long) {
        danmakuJob?.cancel()
        _danmaku.value = null
        _localDanmaku.value = emptyList()
        if (episodeId <= 0L) return
        danmakuJob = viewModelScope.launch {
            when (val r = AnimekoRepository.danmaku(episodeId)) {
                is AniResult.Ok -> _danmaku.value = r.value
                is AniResult.Err -> Unit
            }
            // 本地弹幕并进来(同一话下次重播还能看到自己发过的)
            val local = AnimekoLocalRepository.localDanmakuForEpisode(appContext, episodeId)
            _localDanmaku.value = local.map { it.toDanmakuItem() }
        }
    }

    /**
     * 发送弹幕(本地版)。
     *
     * ★ animeko 的发送接口需要登录(实测 POST /v1/danmaku/{episodeId} 无 token 返回 401),
     *   而本模块不登录任何非 B 站账号, 所以弹幕只落本机:
     *   1. 立刻回填到 [localDanmaku], 播放器把它并进弹幕层即时上屏;
     *   2. 持久化到 Room, 下次播同一话还能看到。
     *
     * @return 是否成功入库
     */
    fun sendDanmaku(
        episodeId: Long,
        text: String,
        positionMillis: Long,
        location: String = "NORMAL",
        color: Int = -1,
        onResult: (Boolean) -> Unit = {},
    ) {
        val trimmed = text.trim()
        if (episodeId <= 0L || trimmed.isEmpty()) {
            onResult(false)
            return
        }
        viewModelScope.launch {
            val entity = AniLocalDanmaku(
                episodeId = episodeId,
                playTimeMillis = positionMillis.coerceAtLeast(0L),
                text = trimmed.take(100),
                color = color,
                location = location,
            )
            AnimekoLocalRepository.addLocalDanmaku(appContext, entity)
            _localDanmaku.value = _localDanmaku.value + entity.toDanmakuItem()
            onResult(true)
        }
    }

    private fun AniLocalDanmaku.toDanmakuItem() = AniDanmakuItem(
        id = "local-$id",
        senderId = "local",
        danmakuInfo = AniDanmakuInfo(
            playTime = playTimeMillis,
            color = color,
            text = text,
            location = location,
        ),
    )

    // -----------------------------------------------------------------
    // 历史 / 缓存 (本地写入)
    // -----------------------------------------------------------------

    /** 播放时记录本地历史（受「记录追番历史」「历史条数上限」控制）。 */
    fun recordPlayback(
        detail: AniSubjectDetail,
        episode: AniEpisode,
        positionMillis: Long,
        durationMillis: Long,
    ) {
        val settings = AniSettingsStore.snapshot(appContext)
        if (!settings.recordWatchHistory) return
        viewModelScope.launch {
            // ★ NonCancellable: 退出播放页瞬间 viewModelScope 会被取消,
            //   不加这个, 兜底写入协程还没落库就没了(历史页空白的根因之一)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                AnimekoLocalRepository.recordPlayback(
                    context = appContext,
                    subject = detail,
                    episode = episode,
                    positionMillis = positionMillis,
                    durationMillis = durationMillis,
                )
                // 超出上限时裁掉最早的记录
                AnimekoLocalRepository.trimHistory(appContext, settings.historyMaxCount)
            }
        }
    }

    fun deleteHistoryEpisode(episodeId: Long) {
        viewModelScope.launch {
            AnimekoLocalRepository.deleteHistoryEpisode(appContext, episodeId)
        }
    }

    fun clearHistory() {
        viewModelScope.launch { AnimekoLocalRepository.clearHistory(appContext) }
    }

    fun removeFavorite(subjectId: Long) {
        viewModelScope.launch {
            AnimekoLocalRepository.removeFavorite(appContext, subjectId)
            if (_isFavorite.value) _isFavorite.value = false
        }
    }
}
