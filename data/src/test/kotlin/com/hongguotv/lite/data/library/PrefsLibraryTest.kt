package com.hongguotv.lite.data.library

import com.hongguotv.core.model.ContentFilter
import com.hongguotv.core.model.FavoriteStatus
import com.hongguotv.core.model.FrameMode
import com.hongguotv.core.model.Progress
import com.hongguotv.core.model.SeasonLine
import com.hongguotv.core.model.Series
import com.hongguotv.core.model.Settings
import com.hongguotv.core.port.DiagnosticsPort
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地库：旧版 prefs 的可读性（迁移）、三个端口的行为、写路径。 */
class PrefsLibraryTest {

    private fun store(vararg pairs: Pair<String, Any?>) = ValidatingMemoryStore(pairs.toMap())

    // ---------- 旧版 prefs 迁移 ----------

    private fun oldSeriesJson(id: String, title: String) = JSONObject()
        .put("id", id).put("title", title).put("cover", "https://img.example/c.jpg")
        .put("description", "旧简介").put("badge", "全 12 集").put("tags", "古装")
        .put("createTime", 0L).put("isComic", false).put("season", 2)

    private fun oldPrefs(): Array<Pair<String, Any?>> = arrayOf(
        "favorites" to JSONArray().put(oldSeriesJson("1", "凡人测试书第二季")).put(oldSeriesJson("2", "完全无关的剧")).toString(),
        "progress" to JSONArray().put(
            JSONObject()
                .put("series", oldSeriesJson("1", "凡人测试书第二季"))
                .put("episodeId", "900").put("episodeIndex", 2)
                .put("position", 65_000L).put("duration", 120_000L)
                .put("completed", false).put("updatedAt", 1_000L)
        ).toString(),
        // 旧版"手动已看"分区：现在不读不写不删（写入口早就没了，留在盘上也不该影响任何行为）
        "watched" to setOf("1"),
        "quality" to 720,
        "playbackSpeed" to 1.5f,
        "autoNext" to false,
        "contentType" to "comic",
        "frameMode" to "ZOOM",
        "startupTab" to 2,
        "seasonSortAsc" to true,
    )

    @Test
    fun readsLegacyPrefsAndMigratesFavoritesToSeries() = runTest {
        // 固定时钟：迁移 addedAt 全等，排序稳定性才可断言
        val lib = PrefsLibrary(store(*oldPrefs()), clock = { 1_000L })
        // 旧版两条收藏：同 base 的"第二季"保留（它就是最新一条），无关剧另成一条
        val favorites = lib.all()
        assertEquals(listOf("凡人测试书", "完全无关的剧"), favorites.map { it.series.title })
        val entry = lib.entry("凡人测试书")
        assertNotNull(entry)
        // description → intro 的映射；released 由 badge 派生
        assertEquals("旧简介", entry!!.series.intro)
        assertTrue(entry.series.released)
        assertEquals(2, entry.series.season)
        assertFalse(lib.isFavorite("凡人测试书第二季"))
    }

    @Test
    fun readsLegacyProgressAndSettings() = runTest {
        val lib = PrefsLibrary(store(*oldPrefs()))
        val progress = lib.progressOf("1")
        assertNotNull(progress)
        assertEquals("900", progress!!.episodeVid)
        assertEquals(2, progress.episodeIndex)
        assertEquals(65_000L, progress.positionMs)
        assertEquals(120_000L, progress.durationMs)
        assertFalse(progress.completed)
        // "看过"的唯一事实是进度高水位，不是旧版的 watched 集合
        assertEquals(2, lib.watchedUpTo("1"))
        val settings = lib.current()
        assertEquals(720, settings.quality)
        assertEquals(1.5f, settings.speed)
        assertEquals(false, settings.autoNext)
        // 旧版存过 "comic"（漫剧档）：2026-12-31 起片库只剩「全部 / 真人剧」，读不出的旧值回落默认档
        assertEquals(ContentFilter.ALL, settings.filter)
        assertEquals(FrameMode.ZOOM, settings.frame)
        assertEquals(2, settings.startupTab)
        assertTrue(settings.seasonSortAsc)
    }

    @Test
    fun migrationRunsOnceAndMarksTheMarkerKey() = runTest {
        val s = store(*oldPrefs())
        PrefsLibrary(s).flush()
        // favoriteSeries 写过即视为已迁移；旧 favorites 分区原样保留（不删数据）
        assertTrue(s.data.containsKey("favoriteSeries"))
        assertTrue(s.data.containsKey("favorites"))
    }

    @Test
    fun corruptPartitionsAreDroppedNotFatal() = runTest {
        val lib = PrefsLibrary(store(
            "progress" to "{not json",
            "seasonGroups" to "[also bad",
            "favoriteSeries" to "{}",
        ))
        assertTrue(lib.history().isEmpty())
        assertNull(lib.seasonLine("任何键"))
        // 坏分区不炸启动，但必须留痕（顺序 = init 的解码顺序）
        assertEquals(listOf("seasonGroups", "progress"), lib.corruptPartitions)
    }

    @Test
    fun corruptHistoryRowIsSkippedWithoutBorrowingTheEpisodeId() = runTest {
        // 旧实现会把 episodeId 当 seriesId 建一条假记录，污染历史与进度；现在整行跳过并留痕
        val bad = JSONObject()
            .put("series", "坏掉的展示元数据")
            .put("episodeId", "900").put("episodeIndex", 2)
            .put("position", 1_000L).put("duration", 100_000L)
            .put("completed", false).put("updatedAt", 2_000L)
        val good = JSONObject()
            .put("seriesId", "7")
            .put("series", SeriesCodec.toJson(Series("7", "正常剧")))
            .put("episodeId", "700").put("episodeIndex", 1)
            .put("position", 1_000L).put("duration", 100_000L)
            .put("completed", false).put("updatedAt", 1_000L)
        val lib = PrefsLibrary(store(
            "favoriteSeries" to "{}",
            "progress" to JSONArray().put(bad).put(good).toString(),
        ))
        assertEquals(listOf("7"), lib.history().map { it.progress.seriesId })
        assertEquals(listOf("progress"), lib.corruptPartitions)
    }

    @Test
    fun historyPrefersTheExplicitSeriesIdOverTheMetadataCopy() = runTest {
        val row = JSONObject()
            .put("seriesId", "42")
            .put("series", JSONObject().put("id", "41").put("title", "旧元数据"))
            .put("episodeId", "900").put("episodeIndex", 2)
            .put("position", 1_000L).put("duration", 100_000L)
            .put("completed", false).put("updatedAt", 1_000L)
        val lib = PrefsLibrary(store("favoriteSeries" to "{}", "progress" to JSONArray().put(row).toString()))
        val entry = lib.history().single()
        assertEquals("42", entry.progress.seriesId)
        assertEquals("42", entry.series.id)
    }

    @Test
    fun historyWritesTheSeriesIdExplicitly() = runTest {
        val s = store("favoriteSeries" to "{}")
        val lib = PrefsLibrary(s)
        lib.save(progress(index = 3, updatedAt = 2_000L, seriesId = "7"))
        lib.flush()
        val row = JSONArray(s.data["progress"] as String).getJSONObject(0)
        assertEquals("7", row.getString("seriesId"))
    }

    // ---------- 进度 ----------

    private fun progress(index: Int, updatedAt: Long, completed: Boolean = false, seriesId: String = "1") = Progress(
        seriesId = seriesId, episodeVid = "${index}00", episodeIndex = index,
        positionMs = 10_000L, durationMs = 100_000L, completed = completed, updatedAt = updatedAt,
    )

    @Test
    fun saveUpsertsHistoryWithMetadataPreserved() = runTest {
        val s = store(*oldPrefs())
        val lib = PrefsLibrary(s)
        lib.save(progress(index = 3, updatedAt = 2_000L))
        lib.flush()
        // 新记录只有 id：盘上旧行的标题不能因为续看一次而消失
        val rows = JSONArray(s.data["progress"] as String)
        assertEquals(1, rows.length())
        assertEquals("凡人测试书第二季", rows.getJSONObject(0).getJSONObject("series").getString("title"))
        assertEquals(3, lib.history()[0].progress.episodeIndex)
    }

    @Test
    fun historyCarriesSeriesMetadataForTheHistoryPage() = runTest {
        // 历史页要画标题与封面：只有 Progress 画不出卡片，端口必须把作品一起交出来
        val lib = PrefsLibrary(store(*oldPrefs()))
        val row = lib.history().single()
        assertEquals("凡人测试书第二季", row.series.title)
        assertEquals("1", row.series.id)
        assertEquals("https://img.example/c.jpg", row.series.cover)
    }

    @Test
    fun rememberFillsTagsOnAnExistingHistoryRowOnly() = runTest {
        // 旧记录的分类常常是空的（历史页信息栏因此缺一段）：播放页拿到详情时补这一行。
        // 只更新已有行——浏览详情不该凭空造一条历史
        val lib = PrefsLibrary(store(*oldPrefs()))
        val before = lib.history().single().series
        assertEquals("古装", before.tags)

        lib.rememberSeries(before.copy(tags = "古装 / 逆袭"))
        assertEquals("古装 / 逆袭", lib.history().single().series.tags)

        // 没有历史的剧：什么都不写
        lib.rememberSeries(before.copy(id = "999", tags = "别的分类"))
        assertEquals(1, lib.history().size)
    }

    @Test
    fun rememberDoesNotEraseFieldsTheDetailResponseLacks() = runTest {
        // 详情接口没有季号与角标：合并时不能把盘上的"第二季 / 全 12 集"抹成 0 与空串
        val lib = PrefsLibrary(store(*oldPrefs()))
        val before = lib.history().single().series
        lib.rememberSeries(before.copy(season = 0, badge = "", cover = "", tags = "古装 / 逆袭"))

        val after = lib.history().single().series
        assertEquals(2, after.season)
        assertEquals("全 12 集", after.badge)
        assertEquals("https://img.example/c.jpg", after.cover)
        assertEquals("古装 / 逆袭", after.tags)
    }

    /**
     * 2026-10-24 验收：历史页信息栏"有的啥也没有"——新记录只有 id，元数据要等季线回填。
     * 库里已经有收藏/季线时，写入当场就该带上标题、分类、季号。
     */
    @Test
    fun saveFillsMetadataFromTheCachedSeasonLine() = runTest {
        val lib = PrefsLibrary(storeWithSeasonLine())
        lib.save(progress(index = 3, updatedAt = 2_000L, seriesId = "2"))
        lib.flush()

        val row = lib.history().single()
        assertEquals("魏家测试书第二季", row.series.title)
        assertEquals("古装 · 逆袭", row.series.tags)
        assertEquals(2, row.series.season)
    }

    /** 盘上已有的"只有 id"旧行：读历史时用同一份季线补全（只补内存，不额外写盘）。 */
    @Test
    fun historyFillsOldRowsWithoutMetadataFromTheSeasonLine() = runTest {
        val legacyRow = JSONObject()
            .put("series", JSONObject().put("id", "2").put("title", ""))
            .put("episodeId", "900").put("episodeIndex", 1)
            .put("position", 1_000L).put("duration", 100_000L)
            .put("completed", false).put("updatedAt", 1_000L)
        val s = store(
            "favoriteSeries" to "{}",
            "seasonGroups" to seasonGroupsJson(),
            "progress" to JSONArray().put(legacyRow).toString(),
        )
        val row = PrefsLibrary(s).history().single()
        assertEquals("魏家测试书第二季", row.series.title)
        assertEquals("古装 · 逆袭", row.series.tags)
    }

    private fun seasonGroupsJson(): String = JSONObject().put(
        "魏家测试书",
        JSONArray(listOf(
            SeriesCodec.toJson(Series("1", "魏家测试书第一季", season = 1, tags = "古装 · 逆袭")),
            SeriesCodec.toJson(Series("2", "魏家测试书第二季", season = 2, tags = "古装 · 逆袭")),
        )),
    ).toString()

    private fun storeWithSeasonLine(vararg extra: Pair<String, Any?>): ValidatingMemoryStore = store(
        "favoriteSeries" to "{}",
        "seasonGroups" to seasonGroupsJson(),
        *extra,
    )

    @Test
    fun identicalPausedCheckpointDoesNotWrite() = runTest {
        val s = store("favoriteSeries" to "{}")
        val lib = PrefsLibrary(s)
        lib.save(progress(index = 1, updatedAt = 1_000L))
        lib.flush()
        val commits = s.commits
        lib.save(progress(index = 1, updatedAt = 1_000L))
        lib.flush()
        assertEquals(commits, s.commits)
    }

    @Test
    fun historyIsCappedAtThirty() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        (0 until 35).forEach { i -> lib.save(progress(index = 0, updatedAt = i.toLong(), seriesId = "$i")) }
        lib.flush()
        assertEquals(30, lib.history().size)
    }

    @Test
    fun watchedUpToDerivesFromTheLatestRow() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        assertEquals(0, lib.watchedUpTo("1"))
        lib.save(progress(index = 5, updatedAt = 1_000L, completed = false))
        assertEquals(5, lib.watchedUpTo("1"))
        lib.save(progress(index = 5, updatedAt = 2_000L, completed = true))
        assertEquals(6, lib.watchedUpTo("1"))
    }

    @Test
    fun clearHistoryLeavesLegacyPartitionsAlone() = runTest {
        val s = store(*oldPrefs())
        val lib = PrefsLibrary(s)
        lib.clearHistory()
        lib.flush()
        assertTrue(lib.history().isEmpty())
        // 旧版 watched 分区不归端口管：清历史不该顺手删掉它（删了就是丢数据）
        assertEquals(setOf("1"), s.data["watched"])
    }

    // ---------- 收藏 ----------

    @Test
    fun toggleUsesTheSeasonBaseKey() = runTest {
        val lib = PrefsLibrary(store())
        assertTrue(lib.toggle(Series("1", "凡人测试书第二季")))
        assertTrue(lib.isFavorite("凡人测试书"))
        assertFalse(lib.isFavorite("凡人测试书第二季"))
        assertFalse(lib.toggle(Series("1", "凡人测试书第三季")))
        assertFalse(lib.isFavorite("凡人测试书"))
    }

    /** 容量治理（V1.0.0）：收藏写入端上限 100，超限淘汰 addedAt 最旧（全等时按插入序）。 */
    @Test
    fun favoritesAreCappedAtOneHundredOnWrite() = runTest {
        val lib = PrefsLibrary(store(), clock = { 1_000L })
        (1..101).forEach { index ->
            assertTrue(lib.toggle(Series(index.toString(), "测试剧${index.toString().padStart(3, '0')}")))
        }
        assertEquals(100, lib.all().size)
        // 第一条被挤掉，第二条与最新一条都在
        assertFalse(lib.isFavorite("测试剧001"))
        assertTrue(lib.isFavorite("测试剧002"))
        assertTrue(lib.isFavorite("测试剧101"))
    }

    /**
     * 旧版上限 500 → 100：解码端必须按 `addedAt` 留**最新**的 100 条。
     *
     * 盘上是插入序（旧行在前），`take(100)` 留下的是最旧的 100 条——升级一次就把最新收藏全丢掉。
     */
    @Test
    fun decodingKeepsTheNewestFavoritesNotTheFirstStoredOnes() = runTest {
        val rows = JSONObject()
        (1..150).forEach { index ->
            val base = "测试剧${index.toString().padStart(3, '0')}"
            rows.put(
                base,
                JSONObject()
                    .put("series", SeriesCodec.toJson(Series(index.toString(), base)))
                    .put("addedAt", index.toLong()),
            )
        }
        val lib = PrefsLibrary(store("favoriteSeries" to rows.toString()))
        val kept = lib.all().map { it.seriesKey }
        assertEquals(100, kept.size)
        assertFalse(lib.isFavorite("测试剧001"))
        assertFalse(lib.isFavorite("测试剧050"))
        assertTrue(lib.isFavorite("测试剧051"))
        assertTrue(lib.isFavorite("测试剧150"))
        // 读回来也是按 addedAt 倒序（最新在最前）
        assertEquals("测试剧150", kept.first())
    }


    /** 篇名季（分宗篇）的标题算不出系列基名：季线缓存在手时按线里的 id 归到基名。 */
    private fun namedSeasonLine(): SeasonLine = SeasonLine(
        listOf(
            Series("1", "凡人测试书分宗篇", season = 1),
            Series("2", "凡人测试书第二季", season = 2),
        ),
    )

    @Test
    fun favoritingANamedSeasonUsesTheSeriesBaseFromTheLine() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        // 详情页先取到季线（键是篇名自己）：这时还没有收藏行
        lib.rememberSeasonLine("凡人测试书分宗篇", namedSeasonLine())
        assertTrue(lib.toggle(Series("1", "凡人测试书分宗篇", season = 1)))

        val entry = lib.all().single()
        assertEquals("凡人测试书", entry.seriesKey)
        assertEquals("收藏页显示系列基名，不是篇名", "凡人测试书", entry.series.title)
        assertNotNull("季线跟着换到基名键，系列页按主键能直接读到", lib.seasonLine("凡人测试书"))
        assertNull(lib.seasonLine("凡人测试书分宗篇"))
    }

    /** 收藏早于季线到手：线到达时把行与线一起归位，收藏页不会一直显示篇名。 */
    @Test
    fun aLineArrivingAfterTheFavoriteMovesItToTheSeriesBase() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        assertTrue(lib.toggle(Series("1", "凡人测试书分宗篇", season = 1)))
        // 还没有季线证据：先按标题键存着
        assertEquals("凡人测试书分宗篇", lib.all().single().seriesKey)

        lib.rememberSeasonLine("凡人测试书分宗篇", namedSeasonLine())
        val entry = lib.all().single()
        assertEquals("凡人测试书", entry.seriesKey)
        assertEquals("凡人测试书", entry.series.title)
        assertNotNull(lib.seasonLine("凡人测试书"))
        assertNull(lib.seasonLine("凡人测试书分宗篇"))
    }

    @Test
    fun unfavoritingAnotherSeasonOfTheSameLineRemovesTheBaseRow() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.rememberSeasonLine("凡人测试书分宗篇", namedSeasonLine())
        lib.toggle(Series("1", "凡人测试书分宗篇", season = 1))
        assertFalse("同一季线里的第二季也能取消这条收藏", lib.toggle(Series("2", "凡人测试书第二季", season = 2)))
        assertTrue(lib.all().isEmpty())
    }

    /** 旧版数据：收藏行与季线都挂在篇名键上，启动时按季线 id 迁移到基名。 */
    @Test
    fun legacyNamedSeasonFavoritesMigrateToTheSeriesBaseOnLoad() = runTest {
        val favorite = JSONObject().put(
            "凡人测试书分宗篇",
            JSONObject()
                .put("series", SeriesCodec.toJson(Series("1", "凡人测试书分宗篇", season = 1)))
                .put("addedAt", 1_000L),
        )
        val s = store(
            "favoriteSeries" to favorite.toString(),
            "seasonGroups" to JSONObject().put(
                "凡人测试书分宗篇",
                JSONArray(namedSeasonLine().seasons.map { SeriesCodec.toJson(it) }),
            ).toString(),
        )
        val lib = PrefsLibrary(s)
        val entry = lib.all().single()
        assertEquals("凡人测试书", entry.seriesKey)
        assertEquals("凡人测试书", entry.series.title)
        assertNotNull(lib.seasonLine("凡人测试书"))
        assertNull(lib.seasonLine("凡人测试书分宗篇"))
        assertTrue(lib.isFavorite("凡人测试书"))
        assertFalse(lib.isFavorite("凡人测试书分宗篇"))
    }

    /** 脏数据防线（V1.0.0 审计 P1-3）：id 不是纯数字的收藏行整条丢弃，其余行不受影响。 */
    @Test
    fun aCorruptFavoriteWithAnInvalidSeriesIdIsDroppedOnLoad() = runTest {
        val favorite = JSONObject()
            .put(
                "正常的剧",
                JSONObject()
                    .put("series", SeriesCodec.toJson(Series("7344236246800000000", "正常的剧", season = 1)))
                    .put("addedAt", 1_000L),
            )
            .put(
                "脏数据的剧",
                JSONObject()
                    .put("series", SeriesCodec.toJson(Series("not-a-number", "脏数据的剧", season = 1)))
                    .put("addedAt", 2_000L),
            )
            .put(
                "空 id 的剧",
                JSONObject()
                    .put("series", SeriesCodec.toJson(Series("", "空 id 的剧", season = 1)))
                    .put("addedAt", 3_000L),
            )
        val lib = PrefsLibrary(store("favoriteSeries" to favorite.toString()))
        assertEquals(listOf("正常的剧"), lib.all().map { it.seriesKey })
        assertTrue(lib.isFavorite("正常的剧"))
        assertFalse(lib.isFavorite("脏数据的剧"))
        assertFalse(lib.isFavorite("空 id 的剧"))
    }

    /** 整条季线都是篇名季：没有基名证据，原样保留（不按标题前缀猜，避免同 IP 误并组）。 */
    @Test
    fun aLineWithoutANumberedSeasonDoesNotGuessABaseName() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.rememberSeasonLine(
            "凡人测试书分宗篇",
            SeasonLine(listOf(Series("1", "凡人测试书分宗篇", season = 1), Series("2", "凡人测试书折桂篇", season = 2))),
        )
        lib.toggle(Series("1", "凡人测试书分宗篇", season = 1))
        assertEquals("凡人测试书分宗篇", lib.all().single().seriesKey)
    }

    @Test
    fun rememberSeasonLineIsLruAndStripped() = runTest {
        val s = store("favoriteSeries" to "{}")
        val lib = PrefsLibrary(s)
        lib.rememberSeasonLine("剧A", SeasonLine(listOf(Series("1", "剧A第一季", intro = "长简介", tags = "标签"), Series("2", "剧A第二季"))))
        lib.rememberSeasonLine("剧B", SeasonLine(listOf(Series("3", "剧B第一季"), Series("4", "剧B第二季"))))
        val line = lib.seasonLine("剧A")
        assertNotNull(line)
        assertEquals("", line!!.seasons.first().intro)
        // 分类要留下：收藏详情页的「分类」行读季线卡片，剥掉就只能整行消失
        assertEquals("标签", line.seasons.first().tags)
        assertEquals(2, line.seasons.size)
        // 单季不落库
        lib.rememberSeasonLine("剧C", SeasonLine(listOf(Series("5", "剧C第一季"))))
        assertNull(lib.seasonLine("剧C"))
    }

    @Test
    fun rememberSeasonLineEvictsTheOldestBeyondTwenty() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        (0 until 21).forEach { i ->
            lib.rememberSeasonLine("剧$i", SeasonLine(listOf(Series("$i", "剧${i}一"), Series("x$i", "剧${i}二"))))
        }
        assertNull(lib.seasonLine("剧0"))
        assertNotNull(lib.seasonLine("剧20"))
    }

    @Test
    fun acknowledgeTracksTheGrowthThenClearsOnConfirmation() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "测试书"))
        // 首次检查：落库，不打新标签
        lib.acknowledge("1", totalEpisodes = 10, at = 1_000L)
        assertEquals(FavoriteStatus.UP_TO_DATE, lib.entry("测试书")!!.status)
        // 新一季上线：total 增长 → NEW_SEASON
        lib.acknowledge("1", totalEpisodes = 14, at = 2_000L)
        assertEquals(FavoriteStatus.NEW_SEASON, lib.entry("测试书")!!.status)
        // 用户看过：total 不变的再次确认 → 标签消掉
        lib.acknowledge("1", totalEpisodes = 14, at = 3_000L)
        assertEquals(FavoriteStatus.UP_TO_DATE, lib.entry("测试书")!!.status)
    }

    @Test
    fun untrackedSeriesAreNotRecorded() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.acknowledge("999", totalEpisodes = 10, at = 1_000L)
        assertNull(lib.entry("999"))
    }

    /**
     * 整轮时间单独存一份，与各部的 checkedAt 分开：单部检查不能推动它，
     * 否则收藏页的自动轮转会被一次详情页检查停 6 小时。
     */
    @Test
    fun theRoundTimestampIsStoredApartFromThePerRowCheckTime() = runTest {
        val store = ValidatingMemoryStore(mapOf("favoriteSeries" to "{}"))
        val lib = PrefsLibrary(store)
        lib.toggle(Series("1", "测试书"))

        assertEquals("新库没有整轮时间", 0L, lib.lastCheckRoundAt())

        // 单部检查写的是这一部的 checkedAt，不碰整轮时间
        lib.acknowledge("1", totalEpisodes = 10, at = 5_000L)
        assertEquals(0L, lib.lastCheckRoundAt())

        lib.markCheckRound(9_000L)
        assertEquals(9_000L, lib.lastCheckRoundAt())

        // 重开一次库：值从盘上读回来（键名与类型都不能漂）
        lib.flush()
        val reopened = PrefsLibrary(ValidatingMemoryStore(store.data))
        assertEquals(9_000L, reopened.lastCheckRoundAt())
    }

    @Test
    fun anUnknownCountOnlyRefreshesTheCheckTime() = runTest {
        // 季线里没有当前季那一格：这次查到了时间，但不知道集数——不能拿旧数字当确认
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "测试书"))
        lib.acknowledge("1", totalEpisodes = 10, at = 1_000L)
        lib.acknowledge("1", totalEpisodes = 0, at = 2_000L)

        val entry = lib.entry("测试书")!!
        assertEquals(2_000L, entry.checkedAt)
        assertEquals(10, entry.currentEpisodes)
        assertEquals(FavoriteStatus.UP_TO_DATE, entry.status)
    }

    @Test
    fun anUnknownCountOnTheFirstCheckStillRecordsTheTime() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "测试书"))
        lib.acknowledge("1", totalEpisodes = 0, at = 1_000L)

        val entry = lib.entry("测试书")!!
        assertEquals(1_000L, entry.checkedAt)
        assertEquals(0, entry.currentEpisodes)
        // 0/0 的行不产生"有新内容"的标记
        assertEquals(FavoriteStatus.UP_TO_DATE, entry.status)
    }

    @Test
    fun aShrunkCountDoesNotClearTheUnreadMark() = runTest {
        // 季线那一格是收藏时的快照：比已知更小只说明这次问到的旧，不是"用户已确认"
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "测试书"))
        lib.acknowledge("1", totalEpisodes = 10, at = 1_000L)
        lib.acknowledge("1", totalEpisodes = 14, at = 2_000L)
        assertEquals(FavoriteStatus.NEW_SEASON, lib.entry("测试书")!!.status)

        lib.acknowledge("1", totalEpisodes = 12, at = 3_000L)
        val entry = lib.entry("测试书")!!
        assertEquals(3_000L, entry.checkedAt)
        assertEquals(14, entry.currentEpisodes)
        assertEquals(FavoriteStatus.NEW_SEASON, entry.status)
    }

    @Test
    fun currentEpisodesExposesTheCurrentSeasonsTotal() = runTest {
        // 角标看 latestEpisodes（最新一季），"这次涨没涨"看 currentEpisodes（当前季）
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("9", "测试书第九季", season = 9))
        lib.acknowledge("9", totalEpisodes = 60, at = 1_000L)
        assertEquals(60, lib.entry("测试书")!!.currentEpisodes)
    }

    @Test
    fun aZeroRowSurvivesTheRoundTrip() = runTest {
        // 0/0 是"查过但集数未知"，落盘后必须能读回来（否则每次都要重新查一遍）
        val raw = JSONObject().put("1", JSONObject().put("total", 0).put("seen", 0).put("checkedAt", 500L)).toString()
        val lib = PrefsLibrary(store("favoriteSeries" to "{}", "favoriteUpdates" to raw))
        lib.toggle(Series("1", "测试书"))

        val entry = lib.entry("测试书")!!
        assertEquals(500L, entry.checkedAt)
        assertEquals(0, entry.currentEpisodes)
    }

    @Test
    fun latestSeasonComesFromTheRememberedLine() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "测试书"))
        lib.rememberSeasonLine("测试书", SeasonLine(listOf(Series("1", "测试书第一季", season = 1), Series("2", "测试书第八季", season = 8))))
        assertEquals(8, lib.entry("测试书")!!.latestSeason)
    }

    @Test
    fun unreleasedSeasonDoesNotBecomeTheLatestSeason() = runTest {
        // 季线里会保留未上线季占位（episode_cnt=0）：角标不能说"第十季已上线"
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("9", "测试书第九季", season = 9))
        lib.rememberSeasonLine(
            "测试书",
            SeasonLine(
                listOf(
                    Series("9", "测试书第九季", season = 9),
                    Series("10", "测试书第十季", season = 10, released = false),
                ),
            ),
        )
        assertEquals(9, lib.entry("测试书")!!.latestSeason)
    }

    @Test
    fun latestEpisodesComeFromTheLatestReleasedSeason() = runTest {
        // 收藏卡"更新到多少集"：读季线里最新已上线季的集数，未上线季不算
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("9", "测试书第九季", season = 9))
        lib.rememberSeasonLine(
            "测试书",
            SeasonLine(
                listOf(
                    Series("9", "测试书第九季", season = 9, episodeCount = 60),
                    Series("10", "测试书第十季", season = 10, released = false, episodeCount = 0),
                ),
            ),
        )
        assertEquals(60, lib.entry("测试书")!!.latestEpisodes)
    }

    @Test
    fun aSingleSeasonFavoriteFallsBackToTheUpdateRecord() = runTest {
        // 单季剧没有季线：集数退回检查更新记录的 total
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("1", "单季剧"))
        lib.acknowledge("1", totalEpisodes = 524, at = 1_000L)
        assertEquals(524, lib.entry("单季剧")!!.latestEpisodes)
    }

    @Test
    fun anUnknownNewSeasonCountIsNotBorrowedFromTheCurrentSeason() = runTest {
        // 第十一季刚上线、季线没给那一季的集数：不能拿第九季的 60 集顶上。
        // 顶上去角标会写成"更新到第十一季 第60集"，数字和"有新季"的标记互相打架。
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("9", "测试书第九季", season = 9))
        lib.acknowledge("9", totalEpisodes = 60, at = 1_000L)
        lib.rememberSeasonLine(
            "测试书",
            SeasonLine(
                listOf(
                    Series("9", "测试书第九季", season = 9, episodeCount = 60),
                    Series("11", "测试书第十一季", season = 11, episodeCount = 0),
                ),
            ),
        )
        val entry = lib.entry("测试书")!!
        assertEquals(11, entry.latestSeason)
        assertEquals(0, entry.latestEpisodes)
    }

    @Test
    fun favoriteEntryExposesItsKeyAndLastCheckTime() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"), clock = { 5_000L })
        lib.toggle(Series("1", "凡人测试书第二季"))
        // 从未检查：时间为 0，页面据此判定"该检查一次"
        assertEquals(0L, lib.entry("凡人测试书")!!.checkedAt)
        lib.acknowledge("1", totalEpisodes = 12, at = 9_000L)
        val entry = lib.entry("凡人测试书")!!
        // 键与检查时间都由实现给出，页面不用从 title 猜、也不用另存一份
        assertEquals("凡人测试书", entry.seriesKey)
        assertEquals(9_000L, entry.checkedAt)
        assertEquals(9_000L, lib.all().single().checkedAt)
    }

    /** 系列页点了哪一季，就把它记成"当前季"——收藏行的 title 仍是系列基名，这条不变量不能破。 */
    @Test
    fun switchingTheCurrentSeasonKeepsTheBaseNameAndMovesTheBadge() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.toggle(Series("6", "凡人测试书第六季", season = 6))
        lib.rememberSeasonLine(
            "凡人测试书",
            SeasonLine(listOf(Series("6", "凡人测试书第六季", season = 6), Series("7", "凡人测试书第七季", season = 7))),
        )
        // 收藏的是第六季，季线里已经有第七季：角标应当说"第七季已上线"
        assertEquals(7, lib.entry("凡人测试书")!!.latestSeason)
        assertTrue(lib.entry("凡人测试书")!!.latestSeason > lib.entry("凡人测试书")!!.series.season)

        lib.setCurrentSeason("凡人测试书", Series("7", "凡人测试书第七季", season = 7))
        val entry = lib.entry("凡人测试书")!!
        assertEquals("7", entry.series.id)
        assertEquals("凡人测试书", entry.series.title)
        assertEquals(7, entry.series.season)
        // 切换后不再是"有新季"
        assertEquals(7, entry.latestSeason)
    }

    @Test
    fun switchingASeasonOnASeriesThatIsNotFavoritedChangesNothing() = runTest {
        val lib = PrefsLibrary(store("favoriteSeries" to "{}"))
        lib.setCurrentSeason("没收藏过的剧", Series("1", "没收藏过的剧第一季", season = 1))
        assertNull(lib.entry("没收藏过的剧"))
    }

    @Test
    fun pruningDropsUpdatesOfUnfavoritedSeries() = runTest {        val s = store("favoriteSeries" to "{}")
        val lib = PrefsLibrary(s)
        lib.toggle(Series("1", "测试书"))
        lib.acknowledge("1", 10, 1_000L)
        lib.toggle(Series("1", "测试书")) // 取消收藏
        lib.flush()
        val updates = JSONObject(s.data["favoriteUpdates"] as String)
        assertEquals(0, updates.length())
    }

    // ---------- 设置 ----------

    @Test
    fun updatePersistsOnlyChangedKeys() = runTest {
        val s = store(*oldPrefs())
        val lib = PrefsLibrary(s)
        lib.flush()
        val commits = s.commits
        lib.update { it.copy(quality = 1080) } // 只有 quality 变
        lib.flush()
        assertEquals(1080, lib.current().quality)
        assertEquals(commits + 1, s.commits)
        assertEquals(1080, s.data["quality"])
        // 未变的键保持原值原样
        assertEquals(1.5f, s.data["playbackSpeed"])
    }

    @Test
    fun settingsRoundTripNormalizesGarbage() = runTest {
        val lib = PrefsLibrary(store("quality" to 999, "playbackSpeed" to 0.1f, "frameMode" to " sideways ", "startupTab" to 99))
        val settings = lib.current()
        assertEquals(1080, settings.quality)
        assertEquals(1f, settings.speed)
        assertEquals(FrameMode.FIT, settings.frame)
        assertEquals(3, settings.startupTab) // 越界收敛到上界 3，不是 0
    }

    @Test
    fun storeFailureIsRecordedNotThrown() = runTest {
        val broken = object : KeyValueStore {
            override fun all(): Map<String, Any?> = emptyMap()
            override fun commit(values: Map<String, Any?>) = throw java.io.IOException("disk full")
        }
        val lib = PrefsLibrary(broken)
        lib.toggle(Series("1", "测试书"))
        lib.flush()
        assertNotNull(lib.lastWriteFailure)
    }

    /** 坏分区与写盘失败必须进诊断（原来只有测试读那两个字段，生产侧静默丢数据）。 */
    @Test
    fun corruptPartitionAndWriteFailureAreReportedToDiagnostics() = runTest {
        val events = mutableListOf<String>()
        val port = object : DiagnosticsPort {
            override fun stage(stage: DiagnosticsPort.Stage, ok: Boolean, detail: String) = Unit
            override fun event(name: String, fields: Map<String, Any?>) {
                events += name
            }
        }
        val broken = object : KeyValueStore {
            override fun all(): Map<String, Any?> = mapOf("progress" to "{ 这不是 json")
            override fun commit(values: Map<String, Any?>) = throw java.io.IOException("disk full")
        }
        val lib = PrefsLibrary(broken, diagnostics = port)
        lib.toggle(Series("1", "测试书"))
        lib.flush()
        assertEquals("prefs.corrupt", events.first())
        // 启动时的旧收藏迁移写一次、toggle 再写一次：两次失败都要留痕
        assertEquals(2, events.count { it == "prefs.write.failed" })
    }
}
