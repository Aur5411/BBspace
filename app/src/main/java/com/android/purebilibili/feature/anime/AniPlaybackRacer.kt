// 文件路径: feature/anime/AniPlaybackRacer.kt
//
// 「起播竞速」：把多个候选源**同时**探一遍，谁先确认能播就先用谁。
//
// ★ 为什么需要它（2026-12 实测）：
//   换源检索已经是并发的（AniMediaSourceRepository.searchStream 每个源一个
//   coroutine，谁先回来谁先 emit），但**播放**仍然是串行的 —— 拿到第一个候选
//   就交给 ExoPlayer，如果这条 CDN 是死的/被墙的，只能等
//   ① ExoPlayer 自己报错，或 ② SOURCE_FAILOVER_WATCHDOG_MS 兜底超时，
//   才开始试下一个源。用户体感就是「点开要转圈十几秒才出画面」。
//
//   实测各采集源给的 m3u8 域名分散在十几个 CDN 上，其中经常有 1~2 个连不通
//   （超时而非快速报错），而剩下的源 160~800ms 就能出分片索引。所以正确做法
//   不是「按顺序一个个试」，而是**并发一起试、谁先活就先播谁**。
//
// ★ 关键设计：**首个成功就立刻返回**（[AniRaceEvent.FirstUsable]），
//   绝不 awaitAll 等全部探完 —— 否则最快 160ms 的源会被最慢 2.5s 的超时源
//   拖成 2.5s 才能起播，反而比串行更慢（实测过，串行 204ms vs 等全部 1913ms）。
//   剩余探测在后台继续跑，跑完再发 [AniRaceEvent.Settled] 用于排序换源队列。
//
// ★ 探测代价：只发一个带 Range 的 GET，读首包就关连接，单条 1~3KB。
//   对番剧播放这点流量可忽略；结果带 2 分钟缓存，流式检索反复触发也不重复探。
package com.android.purebilibili.feature.anime

import com.android.purebilibili.core.network.animeko.AnimekoNetwork
import com.android.purebilibili.data.model.animeko.AniMediaCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 竞速过程中向外发出的事件。 */
sealed interface AniRaceEvent {
    /** 第一个确认可播的候选 —— 调用方应立刻用它起播。 */
    data class FirstUsable(val candidate: AniMediaCandidate) : AniRaceEvent

    /** 全部探测结束，给出按「可播在前 + 耗时升序」排好的完整队列。 */
    data class Settled(
        val ordered: List<AniMediaCandidate>,
        val verifiedUrls: Set<String>,
        val costMs: Long,
    ) : AniRaceEvent
}

/** 一次竞速的最终结果。 */
data class AniRaceResult(
    val ordered: List<AniMediaCandidate>,
    val verifiedUrls: Set<String>,
    val fastest: AniMediaCandidate?,
    val costMs: Long,
)

object AniPlaybackRacer {

    // 起播阶段最忌讳「慢源拖死人」，探测超时压到 2.5s：
    // 正常源 160~800ms 就有回包，2.5s 还没动静的按不可用处理。
    private val client: OkHttpClient = AnimekoNetwork.okHttpClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .writeTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** url -> (是否可播, 耗时)；流式检索会多次触发竞速，缓存避免重复探测。 */
    private val cache = HashMap<String, CachedProbe>()

    private data class CachedProbe(val ok: Boolean, val costMs: Long, val atMs: Long)

    /**
     * 流式竞速：第一个可用候选立刻通过 [AniRaceEvent.FirstUsable] 发出，
     * 全部探完后发 [AniRaceEvent.Settled]。
     *
     * - 只探测**能直链播放**的 HTTP 候选（m3u8/mp4），BT/磁力与本地文件不参与；
     * - 候选 ≤1 条时不做探测，直接 Settled（没有竞速的意义）；
     * - 探测失败的候选不被丢弃，只是排到队列末尾 —— 换源面板仍要能看到它们。
     */
    fun raceStream(
        candidates: List<AniMediaCandidate>,
        limit: Int = DEFAULT_PROBE_LIMIT,
    ): Flow<AniRaceEvent> = channelFlow {
        val t0 = android.os.SystemClock.elapsedRealtime()
        // 本地缓存（file:// / content://）不走网络，直接置顶，不参与竞速。
        val localFirst = candidates.filter {
            it.playableDirectly && !it.url.startsWith("http", ignoreCase = true)
        }
        val remote = candidates.filter {
            it.playableDirectly && it.url.startsWith("http", ignoreCase = true)
        }

        if (remote.size <= 1) {
            send(
                AniRaceEvent.Settled(
                    ordered = dedupeByUrl(localFirst + remote),
                    verifiedUrls = emptySet(),
                    costMs = android.os.SystemClock.elapsedRealtime() - t0,
                )
            )
            awaitClose { }
            return@channelFlow
        }

        val targets = remote.take(limit)
        // 已缓存的结果先兑现：命中缓存时首帧可立即开始，不用等网络。
        val cachedHits = targets.mapNotNull { c ->
            cache[c.url]?.takeIf { isFresh(it) }?.let { c to it }
        }
        val toProbe = targets.filter { c -> cachedHits.none { it.first.url == c.url } }

        cachedHits.filter { it.second.ok }.minByOrNull { it.second.costMs }?.let {
            // 缓存命中的可用源优先，但要等本轮所有「快照」都归位后再 Settled。
            send(AniRaceEvent.FirstUsable(it.first))
        }

        val firstSent = AtomicBoolean(cachedHits.any { it.second.ok })
        val probed = mutableListOf<Pair<AniMediaCandidate, CachedProbe>>()

        val jobs = toProbe.map { c ->
            launch(Dispatchers.IO) {
                val start = android.os.SystemClock.elapsedRealtime()
                val ok = runCatching { probe(c.url) }.getOrDefault(false)
                val hit = CachedProbe(ok, android.os.SystemClock.elapsedRealtime() - start, nowMs())
                synchronized(cache) {
                    cache[c.url] = hit
                    // 简单的容量控制：超过 200 条就清掉过期项
                    if (cache.size > 200) {
                        cache.entries.removeAll { !isFresh(it.value) }
                    }
                }
                synchronized(probed) { probed += c to hit }
                // ★ 首个可用立刻发出去，不等其它探测
                if (ok && firstSent.compareAndSet(false, true)) {
                    send(AniRaceEvent.FirstUsable(c))
                }
            }
        }
        jobs.forEach { it.join() }

        val all = synchronized(probed) { probed.toList() } + cachedHits
        val good = all.filter { it.second.ok }.sortedBy { it.second.costMs }
        val bad = all.filterNot { it.second.ok }
        val untouched = candidates.filter { c -> all.none { it.first.url == c.url } }
        val ordered = dedupeByUrl(localFirst + good.map { it.first } + untouched + bad.map { it.first })

        send(
            AniRaceEvent.Settled(
                ordered = ordered,
                verifiedUrls = good.map { it.first.url }.toSet(),
                costMs = android.os.SystemClock.elapsedRealtime() - t0,
            )
        )
        awaitClose { }
    }

    /**
     * 阻塞版竞速（等全部探完再返回），供非起播场景使用。
     * 起播路径请用 [raceStream]，它能在第一个可用源返回时立即开播。
     */
    suspend fun race(
        candidates: List<AniMediaCandidate>,
        limit: Int = DEFAULT_PROBE_LIMIT,
    ): AniRaceResult = withContext(Dispatchers.IO) {
        var settled: AniRaceEvent.Settled? = null
        var earliest: AniMediaCandidate? = null
        raceStream(candidates, limit).collect { ev ->
            when (ev) {
                is AniRaceEvent.FirstUsable -> if (earliest == null) earliest = ev.candidate
                is AniRaceEvent.Settled -> settled = ev
            }
        }
        val s = settled
        AniRaceResult(
            ordered = s?.ordered ?: candidates,
            verifiedUrls = s?.verifiedUrls ?: emptySet(),
            fastest = earliest ?: s?.ordered?.firstOrNull(),
            costMs = s?.costMs ?: 0L,
        )
    }

    /**
     * 单条直链可用性探测。
     *
     * HLS 索引是文本，读首包就能判断；mp4 用 Range 只要 2KB。
     * 判定标准：HTTP 成功 **且** 首包含有可识别的播放列表/容器标记。
     * 只读首包，不下载整片。
     */
    private fun probe(url: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DL_UA)
            .header("Range", "bytes=0-2047")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return false
            val buf = ByteArray(2048)
            val n = runCatching { resp.body.byteStream().read(buf) }.getOrDefault(-1)
            if (n <= 0) return false
            val head = String(buf, 0, n, Charsets.UTF_8)
            return head.contains("#EXTM3U") ||
                head.contains("#EXTINF") ||
                head.contains("ftyp") ||
                head.contains("moov") ||
                head.contains("mdat")
        }
    }

    private fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

    private fun isFresh(p: CachedProbe): Boolean = nowMs() - p.atMs < CACHE_TTL_MS

    private fun dedupeByUrl(list: List<AniMediaCandidate>): List<AniMediaCandidate> {
        val seen = HashSet<String>(list.size)
        return list.filter { seen.add(it.url) }
    }

    /** 探测条数上限：14 个源全探没必要，前 4 条覆盖绝大多数「首发命中」。 */
    const val DEFAULT_PROBE_LIMIT = 4

    private const val CACHE_TTL_MS = 120_000L

    private const val DL_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
}
