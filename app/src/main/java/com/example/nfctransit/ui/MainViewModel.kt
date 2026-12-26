package com.example.nfctransit.ui

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.NfcA
import android.nfc.tech.NfcF
import android.nfc.tech.TagTechnology
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.example.nfctransit.data.ApplicationMetadata
import com.example.nfctransit.CardProfile
import com.example.nfctransit.CardProfiles
import com.example.nfctransit.ApduUtil
import com.example.nfctransit.parseLegacyCuCardNumber
import com.example.nfctransit.OctopusReader
import com.example.nfctransit.TransitCardReader
import com.example.nfctransit.R
import com.example.nfctransit.data.CardUiCache
import com.example.nfctransit.data.LineRulesStore
import com.example.nfctransit.data.RawRecord
import com.example.nfctransit.data.RecordDecoder
import com.example.nfctransit.data.StationDbUpdater
import com.example.nfctransit.data.TransitData
import com.example.nfctransit.data.TransitOverrideImporter
import com.example.nfctransit.data.TransitOverrideStore
import com.example.nfctransit.data.OverrideDuplicate
import com.example.nfctransit.data.TransitOverrideDuplicates
import com.example.nfctransit.data.FeedbackUploader
import com.example.nfctransit.data.UploadResult
import com.example.nfctransit.data.FeedbackLocationSource
import com.example.nfctransit.data.FeedbackOverride
import com.example.nfctransit.data.TransitOverrideRow
import com.example.nfctransit.data.TransitDbVersion
import com.example.nfctransit.data.TransactionMapper.toUiCard
import com.example.nfctransit.data.TransactionMapper.toUiTransaction
import com.example.nfctransit.data.MonthlyAccumulation
import com.example.nfctransit.data.UiCache
import com.example.nfctransit.data.toSfiInt
import com.example.nfctransit.data.db.AppDatabase
import com.example.nfctransit.data.db.CardAppEntity
import com.example.nfctransit.data.db.CardEntity
import com.example.nfctransit.data.db.ReaderDeviceEntity
import com.example.nfctransit.data.db.UserDatabase
import com.example.nfctransit.data.prefs.AppPreferences
import com.example.nfctransit.data.prefs.CardSortMode
import com.example.nfctransit.data.prefs.CurrentTripRouteDisplayMode
import com.example.nfctransit.data.repo.TransitRepository
import com.example.nfctransit.data.repo.cardIdentityNumbers
import com.example.nfctransit.data.repo.sharesCardIdentity
import com.example.nfctransit.data.route.RouteCacheStore
import com.example.nfctransit.data.route.TransitRouteRepository
import com.example.nfctransit.model.CanonicalTransaction
import com.example.nfctransit.model.CardCountSegment
import com.example.nfctransit.model.CardPalette
import com.example.nfctransit.model.CategorySpending
import com.example.nfctransit.model.CustomChartConfig
import com.example.nfctransit.model.CustomChartData
import com.example.nfctransit.model.StatsDimension
import com.example.nfctransit.model.CityDiscountUi
import com.example.nfctransit.model.DailySpending
import com.example.nfctransit.model.DiscountRegistry
import com.example.nfctransit.model.LineStat
import com.example.nfctransit.model.StationStat
import com.example.nfctransit.model.StatsSummary
import com.example.nfctransit.model.UiCard
import com.example.nfctransit.model.UiCardMetadata
import com.example.nfctransit.model.UiApplicationInfo
import com.example.nfctransit.model.UiTransaction
import com.example.nfctransit.model.WalletBalance
import com.example.nfctransit.model.currency
import com.example.nfctransit.model.spendingByCurrency
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import com.example.nfctransit.util.AppLanguage
import com.example.nfctransit.util.L10n

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = TransitRepository(application)
    private val cardStateCoordinator = CardStateCoordinator()
    private val nfcReadGate = NfcReadGate()
    @Volatile private var activeIsoDep: TagTechnology? = null
    private val _nfcReadMessage = MutableLiveData<StatusMessage?>()
    val nfcReadMessage: LiveData<StatusMessage?> = _nfcReadMessage

    fun consumeNfcReadMessage() { _nfcReadMessage.value = null }

    /** ReaderMode 轮询的射频技术；联名卡第二阶段只轮询另一种技术。 */
    enum class ReaderTech { ALL, ISO_ONLY, FELICA_ONLY }
    private val _readerTech = MutableLiveData(ReaderTech.ALL)
    val readerTech: LiveData<ReaderTech> = _readerTech

    /**
     * 八达通联名卡两阶段读取：Android 一次只激活卡的一种接口（ISO-DEP 或 FeliCa）。
     * 第一阶段读完后短暂只轮询另一种技术，卡仍贴着时会以另一接口再次被发现，两次结果合并为一张卡保存；
     * 超时未发现则按第一阶段结果保存。仅主线程访问。
     */
    private class ComboPending(
        val result: TransitCardReader.ReadResult,
        val fromIso: Boolean,
        val tagId: String,
        val startedAt: Long,
        val timeout: Job
    )
    private var comboPending: ComboPending? = null
    @Volatile private var comboProbing = false

    private fun wantsComboProbe(result: TransitCardReader.ReadResult, fromIso: Boolean): Boolean {
        val type = result.matchedProfile?.cardType ?: return false
        return if (fromIso) type in OCTOPUS_COMBO_ISO_TYPES else type == CardProfiles.OCTOPUS.cardType
    }

    private fun endComboPolling(vararg tagIds: String) {
        comboProbing = false
        // 恢复全技术轮询时仍贴着的卡会被重新发现，短时屏蔽本次已读的标签，避免重复读取/循环切换
        nfcReadGate.suppress(tagIds.toSet(), SystemClock.elapsedRealtime() + COMBO_SUPPRESS_MS)
        _readerTech.value = ReaderTech.ALL
    }

    /** ReaderMode 回调可来自 Binder 线程，先同步准入，再在 ViewModel 生命周期中完成整条链路。 */
    fun onNfcTagDiscovered(tag: Tag) {
        val tagId = ApduUtil.bytesToHex(tag.id)
        if (!nfcReadGate.tryBegin(tagId, SystemClock.elapsedRealtime(), ignoreCooldown = comboProbing)) {
            Log.d("TransitReader", "NFC callback ignored: busy or cooldown")
            return
        }
        viewModelScope.launch {
            try {
                val isoDep = IsoDep.get(tag)
                // 八达通等 FeliCa 卡没有 IsoDep，走 NfcF
                val nfcF = if (isoDep == null) NfcF.get(tag) else null
                if (isoDep == null && nfcF == null) {
                    _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_no_isodep), AppToast.Kind.ERROR)
                    return@launch
                }
                activeIsoDep = isoDep ?: nfcF
                _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_detecting), AppToast.Kind.PROGRESS)
                val startedAt = SystemClock.elapsedRealtime()
                val result = withContext(Dispatchers.IO) {
                    if (isoDep != null) withTagDetails(tag, TransitCardReader(isoDep).read())
                    else OctopusReader(nfcF!!).read()
                }
                activeIsoDep = null
                Log.d("TransitReader", "NFC disconnected after ${SystemClock.elapsedRealtime() - startedAt} ms; raw=${result.rawRecords.size}; interrupted=${result.readError != null}")
                if (result.readError != null) Log.w("TransitReader", "NFC core interrupted: ${result.readError}")
                if (_debugMode.value == true) Log.d("TransitReader", result.rawLog.joinToString("\n"))
                val fromIso = isoDep != null
                val pending = comboPending
                if (pending != null) {
                    // 第二阶段：同一张联名卡的另一接口
                    pending.timeout.cancel()
                    comboPending = null
                    endComboPolling(pending.tagId, tagId)
                    val merged = if (pending.fromIso) OctopusReader.merge(pending.result, result)
                        else OctopusReader.merge(result, pending.result)
                    saveNfcResult(merged ?: pending.result, pending.startedAt)
                    return@launch
                }
                currentSessionNfcLog = result.rawLog
                _nfcLog.value = result.rawLog
                if (result.matchedProfile == null) {
                    _nfcReadMessage.value = StatusMessage(
                        when {
                            result.phoneOctopus -> L10n.str(R.string.nfc_phone_octopus_unsupported)
                            result.readError != null -> L10n.str(R.string.nfc_interrupted)
                            else -> L10n.str(R.string.nfc_unsupported_card)
                        },
                        AppToast.Kind.ERROR
                    )
                    return@launch
                }
                if (result.readError == null && wantsComboProbe(result, fromIso)) {
                    comboProbing = true
                    comboPending = ComboPending(result, fromIso, tagId, startedAt, viewModelScope.launch {
                        delay(COMBO_WINDOW_MS)
                        val timedOut = comboPending ?: return@launch
                        comboPending = null
                        endComboPolling(timedOut.tagId)
                        saveNfcResult(timedOut.result, timedOut.startedAt)
                    })
                    _readerTech.value = if (fromIso) ReaderTech.FELICA_ONLY else ReaderTech.ISO_ONLY
                    _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_combo_probing), AppToast.Kind.PROGRESS)
                    return@launch
                }
                saveNfcResult(result, startedAt)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e("TransitReader", "读取或保存卡片失败", error)
                _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_read_failed), AppToast.Kind.ERROR)
            } finally {
                activeIsoDep?.let { try { it.close() } catch (_: Exception) {} }
                activeIsoDep = null
                nfcReadGate.finish(SystemClock.elapsedRealtime())
            }
        }
    }

    /**
     * ISO-DEP 读取后补充标签层信息：SAK/ATQA/技术列表写入日志并存为 [CardProfiles.NFC_A_INFO_ID] 伪应用
     * （随卡原始数据导出，可判断卡内是否带 M1 区，如 SAK 0x28）。M1 区不读：澳门通 M1 余额密钥由其服务器下发。
     * 未识别的卡（无应用快照）不追加，保持「不支持的卡」提示。
     */
    private fun withTagDetails(tag: Tag, result: TransitCardReader.ReadResult): TransitCardReader.ReadResult {
        if (result.matchedProfile == null) return result
        val nfcA = NfcA.get(tag)
        val techs = tag.techList.joinToString(",") { it.substringAfterLast('.') }
        val log = mutableListOf("TAG UID=${ApduUtil.bytesToHex(tag.id)}, SAK=${nfcA?.let { "%02X".format(it.sak.toInt()) } ?: "-"}, " +
            "ATQA=${nfcA?.atqa?.let(ApduUtil::bytesToHex) ?: "-"}, tech=[$techs]")
        val apps = result.appReads.toMutableList()
        if (nfcA != null) {
            val tagInfo = byteArrayOf(nfcA.sak.toByte()) + nfcA.atqa
            apps.add(TransitCardReader.AppRead(CardProfiles.NFC_A_INFO_ID, ApduUtil.bytesToHex(tagInfo), null, null))
        }
        return result.copy(appReads = apps, rawLog = log + result.rawLog)
    }

    private suspend fun saveNfcResult(result: TransitCardReader.ReadResult, startedAt: Long) {
        val profile = result.matchedProfile ?: return
        currentSessionNfcLog = result.rawLog
        _nfcLog.value = result.rawLog
        try {
            _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_saving), AppToast.Kind.PROGRESS)
            val saved = cardStateCoordinator.withRestoredState { applyNfcData(result) }
            _nfcReadMessage.value = when {
                !saved -> StatusMessage(L10n.str(R.string.nfc_nothing_saved), AppToast.Kind.ERROR)
                result.readError != null -> StatusMessage(
                    L10n.plural(R.plurals.nfc_partial_saved, lastReadCount, lastReadCount), AppToast.Kind.INFO
                )
                // 八达通交易记录服务需密钥，只有余额可读
                profile.cardType == CardProfiles.OCTOPUS.cardType ->
                    StatusMessage(L10n.str(R.string.nfc_saved_octopus_balance_only), AppToast.Kind.SUCCESS)
                lastReadCount == 0 -> StatusMessage(L10n.str(R.string.nfc_saved_no_txns), AppToast.Kind.SUCCESS)
                else -> StatusMessage(
                    L10n.plural(R.plurals.nfc_saved, lastReadCount, profile.name, lastReadCount), AppToast.Kind.SUCCESS
                )
            }
            Log.d("TransitReader", "NFC task finished after ${SystemClock.elapsedRealtime() - startedAt} ms; saved=$saved")
        } catch (error: CancellationException) {
            throw error
        } catch (error: NfcDataSavedException) {
            Log.e("TransitReader", "数据已保存，界面重建失败", error)
            _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_saved_ui_failed), AppToast.Kind.ERROR)
        } catch (error: Exception) {
            Log.e("TransitReader", "读取或保存卡片失败", error)
            _nfcReadMessage.value = StatusMessage(L10n.str(R.string.nfc_read_failed), AppToast.Kind.ERROR)
        }
    }

    override fun onCleared() {
        // close 会中断正在阻塞的 transceive，避免离开应用后留下未关闭的连接。
        activeIsoDep?.let { try { it.close() } catch (_: Exception) {} }
        super.onCleared()
    }

    private class NfcDataSavedException(cause: Exception) : Exception(cause)

    // ── In-memory working set（镜像持久层；UI 派生的唯一来源）──

    private val cardEntities = mutableListOf<CardEntity>()                 // 卡片列表（镜像 cards 表）
    private val canonicalByCard = mutableMapOf<String, List<CanonicalTransaction>>()  // 镜像 transactions_archive

    /** 每卡最近一次读取的应用 SELECT/BALANCE 快照 */
    private val cardAppsByCard = mutableMapOf<String, List<CardAppEntity>>()

    /** 每卡原始记录快照（镜像 raw_records），交易详情页按 SFI 展示原始数据 */
    private val rawRecordsByCard = mutableMapOf<String, List<RawRecord>>()

    /**
     * 每卡已构建的 UI 交易（启动从 UiCache 恢复或构建后派生）。
     * emitCardData 优先用它渲染，避免每次切卡/筛选都重跑 toUiTransaction（并触发 27k 行站名索引加载）；
     * 任何 canonicalByCard 被改写的点都必须同步清掉对应项（重派生出最新 UI）。
     */
    private val cachedTxnsByCard = mutableMapOf<String, List<UiTransaction>>()

    /** 每卡内存状态的写入代次；后台重建只在构建期间无人改写该卡时才落内存，避免覆盖更新的读卡结果 */
    private val cardStateGeneration = mutableMapOf<String, Long>()

    /** 选中卡之外的卡片后台重建；新一轮重建开始时取消上一轮 */
    private var backgroundRebuildJob: Job? = null

    /** 本次会话 APDU 日志（仅内存，导出用；持久化走 SessionLogStore 文件） */
    private var currentSessionNfcLog: List<String> = emptyList()

    /** 最近一次成功读卡解码出的交易条数（供 MainActivity Toast 显示） */
    var lastReadCount: Int = 0
        private set

    // ── Observable state ──

    private val _hasData = MutableLiveData(false)
    val hasData: LiveData<Boolean> = _hasData

    /** 启动恢复/重建中（restore() 完成前为 true），首页据此显示加载态而非误导性的空态 */
    private val _isRestoring = MutableLiveData(true)
    val isRestoring: LiveData<Boolean> = _isRestoring

    private val _cards = MutableLiveData<List<UiCard>>(emptyList())
    val cards: LiveData<List<UiCard>> = _cards

    private val _selectedIndex = MutableLiveData(-1)
    val selectedIndex: LiveData<Int> = _selectedIndex

    private val _selectedCard = MutableLiveData<UiCard?>()
    val selectedCard: LiveData<UiCard?> = _selectedCard

    private val _selectedCardMetadata = MutableLiveData(UiCardMetadata())
    val selectedCardMetadata: LiveData<UiCardMetadata> = _selectedCardMetadata

    private val _selectedRawRecords = MutableLiveData<List<RawRecord>>(emptyList())
    val selectedRawRecords: LiveData<List<RawRecord>> = _selectedRawRecords

    private val _selectedCardApps = MutableLiveData<List<CardAppEntity>>(emptyList())
    val selectedCardApps: LiveData<List<CardAppEntity>> = _selectedCardApps

    /**
     * 当前卡从未实际读卡、全部数据来自外部库导入：导入的应用 read_at 为 0，读卡写入的应用 read_at 为读卡时间。
     * 这类记录的解析可能有误，纠错不允许公开上传。
     */
    fun selectedCardImportOnly(): Boolean {
        val apps = _selectedCardApps.value.orEmpty()
        return apps.isNotEmpty() && apps.none { it.readAt > 0 }
    }

    /**
     * 读卡完成事件：[index] 为读到的卡在列表中的下标；[switchedCard] 表示读到的不是当前选中卡。
     * 换卡时 ViewModel 不切换选中卡，由界面在转场截图后再选中，避免当前页先被换成新卡数据。
     */
    data class CardReadEvent(val index: Int, val switchedCard: Boolean)

    // 读卡后发出事件，供界面打开该卡（新卡或重复读同一张卡）
    private val _cardAdded = MutableLiveData<CardReadEvent?>()
    val cardAdded: LiveData<CardReadEvent?> = _cardAdded

    private val _allTransactions = MutableLiveData<List<UiTransaction>>(emptyList())
    val allTransactions: LiveData<List<UiTransaction>> = _allTransactions

    /**
     * 当前卡各城市优惠展示数据（来自 DiscountRegistry 配置解析卡内月累乘统计；
     * 已按"卡片在该城有消费 + 统计月份 = 当前月份"过滤，顺序与注册表一致）
     */
    private val _selectedCityDiscounts = MutableLiveData<List<CityDiscountUi>>(emptyList())
    val selectedCityDiscounts: LiveData<List<CityDiscountUi>> = _selectedCityDiscounts

    /** 多选筛选：空集合 = 显示全部；非空 = 只显示 transitType 命中的类别 */
    private val _currentFilter = MutableLiveData<Set<String>>(emptySet())
    val currentFilter: LiveData<Set<String>> = _currentFilter

    /** 全文搜索：匹配时间/站点/原始值/类型/城市/金额/余额/协议等字段 */
    private val _searchQuery = MutableLiveData("")
    val searchQuery: LiveData<String> = _searchQuery

    private val _filteredTransactions = MutableLiveData<List<UiTransaction>>(emptyList())
    val filteredTransactions: LiveData<List<UiTransaction>> = _filteredTransactions

    private val _nfcLog = MutableLiveData<List<String>>(emptyList())
    val nfcLog: LiveData<List<String>> = _nfcLog

    private val _topStations = MutableLiveData<List<StationStat>>(emptyList())
    val topStations: LiveData<List<StationStat>> = _topStations

    private val _topLines = MutableLiveData<List<LineStat>>(emptyList())
    val topLines: LiveData<List<LineStat>> = _topLines

    private val _dailySpending = MutableLiveData<List<DailySpending>>(emptyList())
    val dailySpending: LiveData<List<DailySpending>> = _dailySpending

    private val _categorySpending = MutableLiveData<List<CategorySpending>>(emptyList())
    val categorySpending: LiveData<List<CategorySpending>> = _categorySpending

    private val _citySpending = MutableLiveData<List<CategorySpending>>(emptyList())
    val citySpending: LiveData<List<CategorySpending>> = _citySpending

    /** 统计页自定义图表：维度/指标/图表类型由用户选择并持久化，随统计周期/币种一起重算 */
    private val _customChartConfig = MutableLiveData(CustomChartConfig())
    val customChartConfig: LiveData<CustomChartConfig> = _customChartConfig
    private val _customChart = MutableLiveData(CustomChartData())
    val customChart: LiveData<CustomChartData> = _customChart

    fun setCustomChartConfig(config: CustomChartConfig) {
        if (config == _customChartConfig.value) return
        _customChartConfig.value = config
        emitStatsForSelected()
        viewModelScope.launch(Dispatchers.IO) { repo.setStatsCustomChart(config.encode()) }
    }

    // 首页迷你图专用：固定"本周（周一~周日）"7 根柱子，不受统计页周期切换影响
    private val _homeWeeklySpending = MutableLiveData<List<DailySpending>>(emptyList())
    val homeWeeklySpending: LiveData<List<DailySpending>> = _homeWeeklySpending

    /** 首页本周消费合计（按币种分别合计，多币种卡显示 "MOP 13.00 + ¥5.00"） */
    private val _homeWeekTotals = MutableLiveData<Map<String, Double>>(emptyMap())
    val homeWeekTotals: LiveData<Map<String, Double>> = _homeWeekTotals

    /**
     * 统计币种：不同币种金额不能相加/同轴比较，金额类统计（柱图/分类/城市/合计）只统计所选币种。
     * statsCurrencies 为当前卡有消费的币种（>1 时统计页显示切换）；选择按卡记忆。
     */
    private val _statsCurrencies = MutableLiveData<List<String>>(emptyList())
    val statsCurrencies: LiveData<List<String>> = _statsCurrencies
    private val _statsCurrency = MutableLiveData("¥")
    val statsCurrency: LiveData<String> = _statsCurrency
    private val statsCurrencyByCard = mutableMapOf<String, String>()
    private var overviewStatsCurrency: String? = null

    /** 总览统计模式状态：null 表示全选 */
    private var statsOverviewMode = false
    private var overviewCardSelection: Set<String>? = null
    private val _overviewSelectedCardIds = MutableLiveData<Set<String>>(emptySet())
    val overviewSelectedCardIds: LiveData<Set<String>> = _overviewSelectedCardIds
    private val _cardSpending = MutableLiveData<List<CategorySpending>>(emptyList())
    val cardSpending: LiveData<List<CategorySpending>> = _cardSpending
    private val _cardChartColors = MutableLiveData<Map<String, Int>>(emptyMap())
    val cardChartColors: LiveData<Map<String, Int>> = _cardChartColors

    fun cardChartColorsMap(): Map<String, Int> =
        assignCardChartColors(cardEntities.map(::uiCard), Palette.isDark)

    /** 从首页总览入口进入：默认全选所有卡、本周周期 */
    fun enterOverviewStats() {
        statsOverviewMode = true
        overviewCardSelection = null
        currentPeriod = StatsPeriods.WEEK
        _statsPeriod.value = StatsPeriods.WEEK
        currentOffset = 0
        _periodOffset.value = 0
        emitStatsForSelected()
    }

    /** 从单卡页面进入统计：关闭总览模式并切到指定周期 */
    fun enterSingleCardStats(period: String = StatsPeriods.WEEK) {
        statsOverviewMode = false
        setStatsPeriod(period)
    }

    /** 页面重建/返回时同步统计模式，保留当前周期与卡片筛选 */
    fun ensureStatsMode(overview: Boolean) {
        if (statsOverviewMode != overview) {
            statsOverviewMode = overview
            emitStatsForSelected()
        } else if (overview) {
            emitStatsForSelected()
        }
    }

    /** 总览模式更新纳入统计的卡片集合 */
    fun setOverviewSelectedCardIds(ids: Set<String>) {
        val allIds = cardEntities.map { it.cardId }.toSet()
        val filtered = ids.intersect(allIds)
        overviewCardSelection = if (filtered.size == allIds.size) null else filtered
        _overviewSelectedCardIds.value = filtered
        if (statsOverviewMode) emitStatsForSelected()
    }

    fun setStatsCurrency(currency: String) {
        if (statsOverviewMode) {
            overviewStatsCurrency = currency
            _statsCurrency.value = currency
            emitStatsForSelected()
            return
        }
        val index = _selectedIndex.value ?: return
        val cardId = cardEntities.getOrNull(index)?.cardId ?: return
        statsCurrencyByCard[cardId] = currency
        _statsCurrency.value = currency
        emitStatsForSelected()
        emitHomeWeekly(_allTransactions.value.orEmpty())
    }

    /** 选中卡的统计币种：沿用该卡上次选择，否则主钱包币种，再否则消费最多的币种。 */
    private fun resolveStatsCurrency(cardId: String, cardType: String, txns: List<UiTransaction>) {
        val totals = txns.spendingByCurrency()
        val primary = CardProfiles.currencySymbol(primaryProtocolOf(cardType))
        val currencies = (listOf(primary).filter { it in totals } + totals.keys).distinct()
        _statsCurrencies.value = currencies
        _statsCurrency.value = statsCurrencyByCard[cardId]?.takeIf { it in currencies }
            ?: primary.takeIf { it in totals || totals.isEmpty() }
            ?: totals.maxByOrNull { it.value }!!.key
    }

    /** 首页迷你图：本周窗口，柱图按统计币种，合计按币种分别列出。 */
    private fun emitHomeWeekly(txns: List<UiTransaction>) {
        // 首页迷你图固定用"本周"视图（周一~周日），与统计页默认周期保持一致。
        // 先按本周窗口过滤交易，柱高归一化到本周最大值（与统计页周视图一致）；
        // 若直接用全量交易，历史最高消费日会拉大分母，本周柱整体偏矮
        val (weekStart, weekEnd) = periodWindow("本周", 0)
        val week = txns.filter { it.date in weekStart..weekEnd }
        val currency = _statsCurrency.value ?: "¥"
        // 合计先于柱图发布：迷你图在柱图数据变化时重绘并读取合计
        _homeWeekTotals.value = week.spendingByCurrency()
        _homeWeeklySpending.value = computeDailySpending(week.filter { it.currency == currency }, "本周", weekStart, weekEnd)
            .map { it.copy(currency = currency) }
    }

    private val _statsSummary = MutableLiveData(StatsSummary(0.0, 0, 0.0))
    val statsSummary: LiveData<StatsSummary> = _statsSummary

    /** 当前选中卡片的主题色（渐变色起点），用于全站图标/按钮/进度条等主题色统一 */
    private val _mainAccent = MutableLiveData<Long>(Palette.ACCENT_ARGB)
    val mainAccent: LiveData<Long> = _mainAccent

    /** 卡片排序方式：手动，或按最近读取 / 卡名 / 余额自动排序 */
    private val _cardSortMode = MutableLiveData(CardSortMode.MANUAL)
    val cardSortMode: LiveData<CardSortMode> = _cardSortMode
    private val _cardSortAscending = MutableLiveData(false)
    val cardSortAscending: LiveData<Boolean> = _cardSortAscending

    /** 是否保留调试日志（关闭时不写会话日志文件，避免隐私与存储膨胀） */
    private val _debugMode = MutableLiveData(false)
    val debugMode: LiveData<Boolean> = _debugMode

    // 轨迹回放触感反馈（默认开）
    private val _playbackHaptics = MutableLiveData(true)
    val playbackHaptics: LiveData<Boolean> = _playbackHaptics
    private val _playbackSound = MutableLiveData(true)
    val playbackSound: LiveData<Boolean> = _playbackSound

    /** 地图页顶部当前行程是否展开完整换乘过程 */
    private val _currentTripRouteDisplayMode =
        MutableLiveData(CurrentTripRouteDisplayMode.ENDPOINTS_ONLY)
    val currentTripRouteDisplayMode: LiveData<CurrentTripRouteDisplayMode> =
        _currentTripRouteDisplayMode

    /** 站名映射表在线更新：是否进行中 / 结果文案（供设置页状态提示） */
    private val _stationDbUpdating = MutableLiveData(false)
    val stationDbUpdating: LiveData<Boolean> = _stationDbUpdating

    /** 站名映射表下载进度 0..1；null = 进度未知（服务端无长度，或下载完成后的校验/替换阶段） */
    private val _stationDbProgress = MutableLiveData<Float?>(null)
    val stationDbProgress: LiveData<Float?> = _stationDbProgress

    private val _stationDbUpdateStatus = MutableLiveData<String?>(null)
    val stationDbUpdateStatus: LiveData<String?> = _stationDbUpdateStatus

    /** 当前站名映射表版本（yyyyMMddHHmmss UTC+8，显示时转手机本地时区；"0" = 未知，旧库无版本记录） */
    private val _stationDbVersion = MutableLiveData<String?>(null)
    val stationDbVersion: LiveData<String?> = _stationDbVersion

    /**
     * 后台操作（保存/上传纠错、更新站名库、清缓存）的提示：由 MainActivity 统一显示，
     * 发起页面已关闭或用户切到别的页面时也能看到结果。缓冲到 Activity 前台再收。
     */
    private val _toasts = Channel<StatusMessage>(Channel.BUFFERED)
    val toasts: Flow<StatusMessage> = _toasts.receiveAsFlow()

    private fun toast(message: StatusMessage) {
        _toasts.trySend(message)
    }

    private val _feedbackSaving = MutableLiveData(false)
    val feedbackSaving: LiveData<Boolean> = _feedbackSaving

    private val _overrideRows = MutableLiveData<List<TransitOverrideRow>>(emptyList())
    val overrideRows: LiveData<List<TransitOverrideRow>> = _overrideRows

    /** 与映射库重复（完全一致 / 写法相近）的本地映射；null = 尚未检查 */
    private val _overrideDuplicates = MutableLiveData<List<OverrideDuplicate>?>(null)
    val overrideDuplicates: LiveData<List<OverrideDuplicate>?> = _overrideDuplicates


    private val _cacheClearing = MutableLiveData(false)
    val cacheClearing: LiveData<Boolean> = _cacheClearing

    private val _cacheClearStatus = MutableLiveData<String?>(null)
    val cacheClearStatus: LiveData<String?> = _cacheClearStatus

    private val _dbImporting = MutableLiveData(false)
    val dbImporting: LiveData<Boolean> = _dbImporting

    /** 导入结果（成功/失败），一次性：设置页处理后清空 */
    private val _dbImportStatus = MutableLiveData<StatusMessage?>(null)
    val dbImportStatus: LiveData<StatusMessage?> = _dbImportStatus

    // 当前统计周期（本周/本月/本年/全部/自定义）与周期偏移（0=当前，-1=上一期，+1=下一期）
    private var currentPeriod = StatsPeriods.WEEK
    private val _statsPeriod = MutableLiveData(StatsPeriods.WEEK)
    val statsPeriod: LiveData<String> = _statsPeriod
    private var currentOffset = 0
    private val _periodOffset = MutableLiveData(0)
    val periodOffset: LiveData<Int> = _periodOffset
    private val _periodRange = MutableLiveData("")
    val periodRange: LiveData<String> = _periodRange

    // 自定义统计范围（yyyy-MM-dd）；未设置时为空串
    private var customStart = ""
    private var customEnd = ""
    private val _customRange = MutableLiveData("" to "")
    val customRange: LiveData<Pair<String, String>> = _customRange

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private val autoGeneratedCardNames = setOf(
        "深圳通", "岭南通", "苏州通", "天府通", "数字城市一卡通", "交通联合卡", "澳门通", "八达通",
        // 旧版误把 TFT 标为天津，保留以便已存卡名自动改正
        "天津通", "天津通 (TFT)"
    ) + CardProfiles.known.map { it.name } + CardProfiles.OCTOPUS.name

    init {
        viewModelScope.launch {
            try {
                cardStateCoordinator.initialize { restore() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("MainViewModel", "restore 失败", e)
            }
        }
    }

    /** 启动加载：从 DataStore + Room 用户库恢复；每张卡优先读上次的 UI 构建缓存，无缓存/失效再重建 */
    private suspend fun restore() = coroutineScope {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            // 安装/升级后只清理一次 UI 构建缓存；普通重启沿用缓存。
            val app = getApplication<Application>()
            val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
            val installMarker = "${packageInfo.versionName}:${packageInfo.lastUpdateTime}"
            if (AppPreferences.markAppInstall(app, installMarker)) {
                withContext(Dispatchers.IO) { UiCache.clearAll(app) }
            }
            // 首次进入版本追踪时初始化 db_version；须在 createFromAsset 拷贝前执行，
            // 才能区分「全新安装（无库）」与「老库升级（库已存在）」。
            AppPreferences.initDbVersion(getApplication())
            // 用户库与映射库独立。纠错必须先于索引，缓存校验必须等映射库完成版本检查。
            val mapping = launch(Dispatchers.IO) {
                TransitOverrideImporter.import(app)
                TransitData.warmup()
                Log.d("Startup", "Transit mapping ready in ${SystemClock.elapsedRealtime() - startedAt} ms")
            }
            _debugMode.value = repo.isDebugMode()
            _playbackHaptics.value = repo.isPlaybackHaptics()
            _playbackSound.value = repo.isPlaybackSound()
            _currentTripRouteDisplayMode.value = repo.getCurrentTripRouteDisplayMode()
            _customChartConfig.value = CustomChartConfig.decode(repo.getStatsCustomChart())
            repo.migrateCuCardNumbers()
            // 修复旧版本启动抢读留下的重复 UUID，保留全部交易和用户自定义元数据。
            if (repo.coalesceDuplicateCards() > 0) {
                withContext(Dispatchers.IO) { UiCache.clearAll(app) }
            }
            // 卡片身份与卡号来自卡上应用：先完整载入应用表，读卡匹配不依赖单卡状态是否构建成功
            cardAppsByCard.clear()
            cardAppsByCard.putAll(repo.loadAllCardApps().groupBy { it.cardId })
            val cards = repo.loadCards()
                .map { card ->
                    val mappedName = cardAppsByCard[card.cardId].orEmpty()
                        .mapNotNull { it.appCardNumber?.takeIf(String::isNotEmpty) }
                        .asSequence()
                        .mapNotNull(TransitData::cardName)
                        .firstOrNull()
                    if (mappedName != null && card.name in autoGeneratedCardNames) {
                        val renamed = card.copy(name = mappedName)
                        repo.updateCardName(card.cardId, mappedName)
                        renamed
                    } else {
                        card
                    }
                }
                .map { card ->
                    // 旧版深色卡面一次性迁移到同序号马卡龙色；用户自选的新调色板颜色不受影响
                    val migrated = CardPalette.migrateLegacy(card.gradientStartColor) ?: return@map card
                    repo.updateCardColors(card.cardId, migrated.first, migrated.second)
                    card.copy(gradientStartColor = migrated.first, gradientEndColor = migrated.second)
                }
            mapping.join()
            if (cards.isEmpty()) return@coroutineScope
            val order = repo.getCardOrder()
            val selectedId = repo.getSelectedCardId()
            val sortMode = repo.getCardSortMode()
            _cardSortAscending.value = repo.getCardSortAscending() ?: sortMode.defaultAscending
            _cardSortMode.value = sortMode

            // 按 cardOrder 排序（不在顺序里的放后面）
            cardEntities.clear()
            cardEntities.addAll(
                cards.sortedBy { c ->
                    order.indexOf(c.cardId).let { if (it < 0) Int.MAX_VALUE else it }
                }
            )
            // 每张卡的构建/加载都在 Default 线程（decodeArchive / Gson 解析是 CPU 密集），结果回主线程落内存；
            // 单张卡失败不影响其余卡片（缓存命中的直接恢复，未命中的重建）
            cachedTxnsByCard.clear()
            val dbVersion = uiCacheVersion()
            cardEntities.forEach { card ->
                val state = try {
                    withContext(Dispatchers.Default) { loadCardState(card, dbVersion = dbVersion) }
                } catch (e: Exception) {
                    Log.e("MainViewModel", "加载卡片 ${card.cardId} 失败", e)
                    null
                }
                if (state != null) applyCardState(card.cardId, state)
            }

            sortCardsByMode()
            val uiCards = cardEntities.map(::uiCard)
            _cards.value = uiCards
            _hasData.value = true
            val idx = if (selectedId != null) {
                uiCards.indexOfFirst { it.id == selectedId }.let { if (it < 0) 0 else it }
            } else 0
            selectCardByIndex(idx)
        } finally {
            Log.d("Startup", "Restore finished in ${SystemClock.elapsedRealtime() - startedAt} ms")
            _isRestoring.value = false
        }
    }

    /** 一张卡构建完成的全部渲染状态（在后台线程组装，回主线程经 applyCardState 落内存）。
     *  月累乘统计不在此列：展示前现算（emitCardData），避免跨月/重读后的陈旧快照 */
    private data class BuiltCardState(
        val canonicals: List<CanonicalTransaction>,
        val txns: List<UiTransaction>,
        val raws: List<RawRecord>,
        val apps: List<CardAppEntity>
    )

    private fun applyCardState(cardId: String, state: BuiltCardState) {
        cardStateGeneration[cardId] = (cardStateGeneration[cardId] ?: 0L) + 1
        canonicalByCard[cardId] = state.canonicals
        cachedTxnsByCard[cardId] = state.txns
        rawRecordsByCard[cardId] = state.raws
        cardAppsByCard[cardId] = state.apps
    }

    /**
     * 载入一张卡的渲染状态：缓存命中（archive row_id 未变）→ 直接恢复已构建的 canonical + UI 交易；
     * 否则重建（decodeArchive → toUiTransaction）并回写缓存。raw_records 总是现读，
     * CPU 密集部分在调用方线程执行。不直接改内存 map，由调用方回主线程应用。
     *
     * @param forceRebuild 忽略缓存强制重建（站名映射表更新/清缓存后站名与 ID 可能变化，须重新解析）
     */
    /** UI 磁盘缓存键：站名库版本 + 城市边界版本 + 界面语言（缓存里的站名/文案按语言生成） */
    private suspend fun uiCacheVersion(): String =
        AppPreferences.getDbVersion(getApplication()) + "|" + TransitData.locationDataVersion() +
            "|" + AppLanguage.locale().toLanguageTag() + "|u" + UserDatabase.VERSION + "|src|lntIssue|aidLabel|hexTerm|instCity"

    private suspend fun loadCardState(card: CardEntity, forceRebuild: Boolean = false, dbVersion: String?): BuiltCardState {
        val ctx = getApplication<Application>()
        val cardId = card.cardId
        val rawRecs = repo.loadRawRecords(cardId)
        repo.backfillArchiveFromRaw(
            cardId = cardId,
            cardType = card.cardType,
            rawRecords = rawRecs,
            currentYear = Calendar.getInstance().get(Calendar.YEAR)
        )
        val archiveRowId = repo.maxArchiveRowId(cardId) ?: 0L
        val appRows = repo.loadCardApps(cardId)
        val cached = if (forceRebuild) null else UiCache.load(ctx, cardId, archiveRowId, dbVersion)
        return if (cached != null) {
            BuiltCardState(cached.canonicals, cached.txns, rawRecs, appRows)
        } else {
            val archive = repo.loadArchive(cardId, rawRecs)
            val canonicals = RecordDecoder.decodeArchive(card.cardType, archive, RecordDecoder.lntIssueDate(rawRecs))
            val txns = enrichProtocols(canonicals, rawRecs).toUiTransactions(card.cardType)
            UiCache.save(ctx, cardId, CardUiCache(archiveRowId, canonicals, txns, dbVersion))
            BuiltCardState(canonicals, txns, rawRecs, appRows)
        }
    }

    /**
     * 站名映射表更新 / 清缓存后：所有卡强制重解码（站名与 ID 可能变化）并重建缓存。
     * 先重建并刷新当前选中卡后返回（调用方随即报成功）；其余卡在后台逐张重建。
     */
    private suspend fun rebuildAllCardsAndRefresh() {
        backgroundRebuildJob?.cancel()
        cachedTxnsByCard.clear()
        val dbVersion = uiCacheVersion()
        val selected = cardEntities.getOrNull(_selectedIndex.value ?: -1)
        if (selected != null) {
            rebuildCard(selected, dbVersion)
            emitCardData(selected.cardId)
        }
        val rest = cardEntities.filter { it.cardId != selected?.cardId }
        if (rest.isEmpty()) return
        backgroundRebuildJob = viewModelScope.launch {
            for (card in rest) {
                rebuildCard(card, dbVersion)
                // 后台期间切到了这张卡或处于总览模式：用新状态刷新
                if (statsOverviewMode || cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId == card.cardId) {
                    emitCardData(cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId ?: card.cardId)
                }
            }
        }
    }

    private suspend fun rebuildCard(card: CardEntity, dbVersion: String) {
        try {
            val cardStartedAt = SystemClock.elapsedRealtime()
            val generation = cardStateGeneration[card.cardId]
            val state = withContext(Dispatchers.Default) {
                loadCardState(card, forceRebuild = true, dbVersion = dbVersion)
            }
            // 卡已删除，或构建期间被读卡等写入了更新的状态：丢弃本次结果
            if (cardEntities.none { it.cardId == card.cardId }) return
            if (cardStateGeneration[card.cardId] != generation) return
            applyCardState(card.cardId, state)
            Log.d("OverrideSave", "rebuild card ${card.cardId}: ${SystemClock.elapsedRealtime() - cardStartedAt} ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 单张卡失败不拖垮其余卡片（与 restore() 一致）
            Log.e("MainViewModel", "重建卡片 ${card.cardId} 失败", e)
        }
    }

    // ── NFC 数据加载（等待恢复 → 串行解码/合并/持久化/重建）──

    /** 在协调锁中匹配身份、落库、构建；事务成功前不修改内存镜像。 */
    private suspend fun applyNfcData(result: TransitCardReader.ReadResult): Boolean {
        lastReadCount = 0
        currentSessionNfcLog = result.rawLog
        val profile = result.matchedProfile ?: return false
        val cardNumber = result.cardInfo?.cardNumber ?: ""
        val secondCardNumber = result.secondCardInfo?.cardNumber ?: ""
        val legacyCardNumber = if (profile.cardType == "CU") {
            result.cardInfo?.rawHex?.let { parseLegacyCuCardNumber(ApduUtil.hexToBytes(it)) }.orEmpty()
        } else ""
        val displayName = cardDisplayName(profile, cardNumber, secondCardNumber)
        // 卡号属于读出它的应用（appReads.cardNumber）；未知卡没有应用卡号，只有芯片 UID
        val appNumbers = cardIdentityNumbers(*result.appReads.map { it.cardNumber }.toTypedArray())
        val chipUid = cardNumber.takeIf { profile.cardType == CardProfiles.UNKNOWN.cardType && it.isNotEmpty() }

        // 解码（读卡展示与归档共用同一条解析路径）。
        // 只把交易 SFI（0x18/0x1E + 各卡附加区）交给解码器；raw_records 里的信息/统计扇区
        // （0x15/0x19/0x08…）只存库不参与交易解析，否则会被 parseFareRecords 当交易误解析。
        val records = RecordDecoder.transactionRecords(profile.cardType, result.rawRecords)
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val decodeStartedAt = SystemClock.elapsedRealtime()
        val decoded = withContext(Dispatchers.Default) {
            RecordDecoder.decodeCard(
                profile.cardType, records, result.statsMonth, currentYear,
                RecordDecoder.lntIssueDate(result.rawRecords)
            )
        }
        Log.d("TransitReader", "Decode: ${SystemClock.elapsedRealtime() - decodeStartedAt} ms")
        if (decoded.display.isEmpty() && appNumbers.isEmpty() && chipUid == null) return false
        lastReadCount = decoded.display.size
        val now = System.currentTimeMillis()

        // 匹配已有卡：任一应用卡号相同即同一张卡（双协议卡换协议识别、八达通联名卡单接口读取都靠这里归并）。
        fun cardWithNumbers(numbers: Set<String>) = cardEntities.firstOrNull { card ->
            sharesCardIdentity(numbers, cardIdentityNumbers(*cardAppsByCard[card.cardId].orEmpty().map { it.appCardNumber }.toTypedArray()))
        }
        var existing = appNumbers.takeIf { it.isNotEmpty() }?.let(::cardWithNumbers)
        if (existing == null && legacyCardNumber.isNotEmpty() && legacyCardNumber != cardNumber) {
            existing = cardWithNumbers(setOf(legacyCardNumber))
        }
        if (existing == null && profile.cardType == "CU") {
            val infoHex = result.cardInfo?.rawHex.orEmpty()
            if (infoHex.isNotEmpty()) {
                existing = cardEntities.firstOrNull { card ->
                    rawRecordsByCard[card.cardId].orEmpty().any { raw ->
                        raw.sfi == profile.infoSfi && raw.recNo == 0 &&
                            raw.hex.equals(infoHex, ignoreCase = true)
                    }
                }
            }
        }
        if (existing == null && chipUid != null) {
            existing = cardEntities.firstOrNull { it.chipUid == chipUid }
        }
        // 已是联名卡（主卡型为 ISO 侧）却只读到八达通：只追加八达通应用/原始数据，不改卡型与名称
        val octopusOnly = existing?.takeIf {
            profile.cardType == CardProfiles.OCTOPUS.cardType && it.cardType != CardProfiles.OCTOPUS.cardType
        }
        val cardId = existing?.cardId ?: UUID.randomUUID().toString()
        val (gradStart, gradEnd) = existing?.let {
            it.gradientStartColor to it.gradientEndColor
        } ?: nextCardColor()

        // 双协议卡只读到 TU 时保留原卡型：卡上已有该卡型主钱包的应用
        val existingApps = existing?.let { cardAppsByCard[it.cardId] }.orEmpty()
        val keepsDualType = profile.cardType == "TU" && existing?.cardType in CardProfiles.DUAL_TU_TYPES &&
            existingApps.any {
                CardProfiles.protocolForAid(it.selectedAid) == CardProfiles.primaryProtocol(existing!!.cardType)
            }
        val effectiveCardType = octopusOnly?.cardType ?: if (keepsDualType) existing!!.cardType else profile.cardType

        val existingOctopusOffset = existingApps.firstOrNull { it.selectedAid == OctopusReader.SYSTEM_CODE }?.balanceOffset
        val appRows = result.appReads.map { app ->
            val isOctopus = app.selectedAid == OctopusReader.SYSTEM_CODE
            val balanceFen = if (isOctopus && existingOctopusOffset != null) {
                OctopusReader.balanceFenFromHex(app.balanceResp, existingOctopusOffset) ?: app.balanceFen
            } else {
                app.balanceFen
            }
            CardAppEntity(
                cardId = cardId,
                selectedAid = app.selectedAid,
                appCardNumber = app.cardNumber,
                selectResp = app.selectResp,
                balanceFen = balanceFen,
                balanceResp = app.balanceResp,
                readAt = now,
                balanceOffset = existingOctopusOffset.takeIf { isOctopus }
            )
        }

        val entity = CardEntity(
            cardId = cardId,
            name = octopusOnly?.name ?: existing?.name?.takeUnless { it in autoGeneratedCardNames } ?: displayName,
            cardType = effectiveCardType,
            chipUid = chipUid ?: existing?.chipUid,
            gradientStartColor = gradStart,
            gradientEndColor = gradEnd,
            createdAt = existing?.createdAt ?: now,
            lastReadAt = now
        )
        val cardOrder = cardEntities.map { it.cardId }.let { if (cardId in it) it else it + cardId }
        val savedCanon = canonicalByCard[cardId]
        val savedTxns = cachedTxnsByCard[cardId]
        val saveStartedAt = SystemClock.elapsedRealtime()
        val archiveChanged = withContext(Dispatchers.IO) {
            repo.persistNfcRead(entity, result.rawRecords, decoded.archive, appRows)
        }
        Log.d("TransitReader", "Database: ${SystemClock.elapsedRealtime() - saveStartedAt} ms; archiveChanged=$archiveChanged")
        try {
            val buildStartedAt = SystemClock.elapsedRealtime()
            val state = withContext(Dispatchers.IO) {
                val rawRecs = repo.loadRawRecords(cardId)
                val appRecs = repo.loadCardApps(cardId)
                val canReuse = !archiveChanged && existing?.cardType == effectiveCardType &&
                    savedCanon != null && savedTxns != null
                val built = if (canReuse) {
                    BuiltCardState(savedCanon!!, savedTxns!!, rawRecs, appRecs)
                } else {
                    val archive = repo.loadArchive(cardId, rawRecs)
                    withContext(Dispatchers.Default) {
                        val canon = RecordDecoder.decodeArchive(effectiveCardType, archive, RecordDecoder.lntIssueDate(rawRecs))
                        BuiltCardState(canon, enrichProtocols(canon, rawRecs).toUiTransactions(effectiveCardType), rawRecs, appRecs)
                    }
                }
                if (!canReuse) {
                    val archiveRowId = repo.maxArchiveRowId(cardId) ?: 0L
                    val dbVersion = uiCacheVersion()
                    UiCache.save(getApplication(), cardId, CardUiCache(archiveRowId, built.canonicals, built.txns, dbVersion))
                }
                // 卡数据已经提交，轻量设置或调试日志失败不应被报告为保存失败。
                try {
                    repo.setCardOrder(cardOrder)
                    repo.writeSessionLog(cardId, result.rawLog)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Log.w("TransitReader", "保存读卡附属设置/日志失败", error)
                }
                built
            }
            Log.d("TransitReader", "Build display: ${SystemClock.elapsedRealtime() - buildStartedAt} ms")
            val previousCardId = cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId
            val listIndex = cardEntities.indexOfFirst { it.cardId == cardId }
            if (listIndex >= 0) cardEntities[listIndex] = entity else cardEntities.add(entity)
            applyCardState(cardId, state)
            sortCardsByMode()
            val updatedCards = cardEntities.map(::uiCard)
            _cards.value = updatedCards
            _hasData.value = true
            val index = updatedCards.indexOfFirst { it.id == cardId }
            val switchedCard = previousCardId != cardId
            // 同一张卡：就地刷新当前展示；换卡：交给界面在转场时选中
            if (!switchedCard) selectCardByIndex(index)
            _cardAdded.value = CardReadEvent(index, switchedCard)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw NfcDataSavedException(error)
        }
        return true
    }

    /** 按卡号选中卡片；卡已被删除时忽略 */
    fun selectCardById(cardId: String) {
        val index = cardEntities.indexOfFirst { it.cardId == cardId }
        if (index >= 0) selectCardByIndex(index)
    }

    fun selectCardByIndex(index: Int) {
        val list = _cards.value ?: return
        if (index !in list.indices) return
        _selectedIndex.value = index
        val cardId = cardEntities.getOrNull(index)?.cardId ?: return
        viewModelScope.launch(Dispatchers.IO) { repo.setSelectedCardId(cardId) }
        emitCardData(cardId)
    }

    /**
     * 重新发布当前卡的派生 UI 状态，不改变选中卡，也不写入持久层。
     * 用于系统从后台恢复后，Fragment 的动态子视图需要重新绑定当前值的场景。
     */
    fun refreshSelectedCardData() {
        val cardId = cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId ?: return
        emitCardData(cardId)
    }

    /** 更新当前卡片的展示名并持久化到 cards.name。 */
    fun renameSelectedCard(name: String): Boolean {
        val normalized = name.trim()
        if (normalized.isEmpty()) return false
        val index = _selectedIndex.value ?: return false
        val current = cardEntities.getOrNull(index) ?: return false
        if (current.name == normalized) return true

        val updated = current.copy(name = normalized)
        cardEntities[index] = updated
        sortCardsByMode()
        _cards.value = cardEntities.map(::uiCard)
        emitCardData(updated.cardId)
        viewModelScope.launch(Dispatchers.IO) {
            repo.updateCardName(updated.cardId, normalized)
        }
        return true
    }

    fun setSelectedCardColors(startColor: Long, endColor: Long) {
        val index = _selectedIndex.value ?: return
        val current = cardEntities.getOrNull(index) ?: return
        if (current.gradientStartColor == startColor && current.gradientEndColor == endColor) return

        val updated = current.copy(
            gradientStartColor = startColor,
            gradientEndColor = endColor
        )
        cardEntities[index] = updated
        _cards.value = cardEntities.map(::uiCard)
        emitCardData(updated.cardId)
        viewModelScope.launch(Dispatchers.IO) {
            repo.updateCardColors(updated.cardId, startColor, endColor)
        }
    }

    fun setSelectedOctopusBalanceOffset(offset: Long) {
        val targetOffset = OctopusReader.effectiveOffset(offset)
        val index = _selectedIndex.value ?: return
        val card = cardEntities.getOrNull(index) ?: return
        val apps = cardAppsByCard[card.cardId].orEmpty()
        val appIndex = apps.indexOfFirst { it.selectedAid == OctopusReader.SYSTEM_CODE }
        if (appIndex < 0) return
        val app = apps[appIndex]
        if (OctopusReader.effectiveOffset(app.balanceOffset) == targetOffset) return

        val rawBalanceHex = rawRecordsByCard[card.cardId].orEmpty()
            .firstOrNull { it.selectedAid == OctopusReader.SYSTEM_CODE && it.sfi == OctopusReader.BALANCE_SERVICE }
            ?.hex
        val updatedBalanceFen = OctopusReader.recalculateBalanceFen(
            balanceRespHex = app.balanceResp,
            rawBalanceHex = rawBalanceHex,
            currentBalanceFen = app.balanceFen,
            previousOffset = app.balanceOffset,
            newOffset = targetOffset
        )
        val updatedApp = app.copy(balanceOffset = targetOffset, balanceFen = updatedBalanceFen)
        cardAppsByCard[card.cardId] = apps.toMutableList().apply { set(appIndex, updatedApp) }
        sortCardsByMode()
        _cards.value = cardEntities.map(::uiCard)
        emitCardData(card.cardId)
        viewModelScope.launch(Dispatchers.IO) {
            repo.updateAppBalanceOffset(updatedApp.appId, targetOffset, updatedBalanceFen)
        }
    }

    fun cardColorOptions(): List<Pair<Long, Long>> = cardPalette

    fun clearCardAdded() {
        _cardAdded.value = null
    }

    /** 卡片排序：按给定 cardId 顺序重排内存列表并持久化，保持当前选中卡不变 */
    fun applyCardOrder(orderedIds: List<String>) {
        if (cardEntities.size < 2) return
        val byId = cardEntities.associateBy { it.cardId }
        val reordered = mutableListOf<CardEntity>()
        val seen = mutableSetOf<String>()
        for (id in orderedIds) {
            val e = byId[id] ?: continue
            reordered.add(e)
            seen.add(id)
        }
        // 兜底：未出现在新顺序里的卡排到最后
        reordered.addAll(cardEntities.filter { it.cardId !in seen })
        cardEntities.clear()
        cardEntities.addAll(reordered)

        val selectedId = _selectedCard.value?.id
        val newIndex = reordered.indexOfFirst { it.cardId == selectedId }
        if (newIndex >= 0) _selectedIndex.value = newIndex
        _cards.value = reordered.map(::uiCard)
        viewModelScope.launch(Dispatchers.IO) { repo.setCardOrder(reordered.map { it.cardId }) }
    }

    /** 设置排序方式与升降序：手动时按给定顺序重排；自动时立即按新方式排序并持久化顺序 */
    fun setCardSortMode(mode: CardSortMode, ascending: Boolean, manualOrder: List<String>) {
        _cardSortMode.value = mode
        _cardSortAscending.value = ascending
        viewModelScope.launch(Dispatchers.IO) { repo.setCardSortMode(mode, ascending) }
        if (mode == CardSortMode.MANUAL) {
            applyCardOrder(manualOrder)
            return
        }
        sortCardsByMode()
        _cards.value = cardEntities.map(::uiCard)
        val ids = cardEntities.map { it.cardId }
        viewModelScope.launch(Dispatchers.IO) { repo.setCardOrder(ids) }
    }

    /** 自动排序模式下按当前方式重排 cardEntities（调用方随后发布 _cards），选中卡跟随移动 */
    private fun sortCardsByMode() {
        val mode = _cardSortMode.value ?: CardSortMode.MANUAL
        if (mode == CardSortMode.MANUAL || cardEntities.size < 2) return
        val selectedId = cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId
        val byId = cardEntities.associateBy { it.cardId }
        val ascending = _cardSortAscending.value ?: mode.defaultAscending
        val sorted = cardEntities.map(::uiCard).sortedByMode(mode, ascending).mapNotNull { byId[it.id] }
        cardEntities.clear()
        cardEntities.addAll(sorted)
        val newIndex = sorted.indexOfFirst { it.cardId == selectedId }
        if (newIndex >= 0) _selectedIndex.value = newIndex
    }

    fun setFilter(selected: Set<String>) {
        _currentFilter.value = selected
        applyTransactionFilter()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        applyTransactionFilter()
    }

    private fun applyTransactionFilter() {
        val all = _allTransactions.value ?: return
        _filteredTransactions.value =
            filterTransactions(all, _currentFilter.value ?: emptySet(), _searchQuery.value ?: "")
    }

    /** 切换统计周期（本周/本月/本年/全部/自定义），重置到当前周期 */
    fun setStatsPeriod(period: String) {
        currentPeriod = period
        _statsPeriod.value = period
        currentOffset = 0
        _periodOffset.value = 0
        // 首次切到自定义时给一个默认范围（本月 1 号 ~ 今天），避免空窗口导致整表退化为全量
        if (period == StatsPeriods.CUSTOM && (customStart.isEmpty() || customEnd.isEmpty())) {
            setCustomRange(
                dayFmt.format(Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }.time),
                dayFmt.format(Calendar.getInstance().time)
            )
            return
        }
        emitStatsForSelected()
    }

    /** 设置自定义日期范围并立即重算统计（起 <= 止才接受） */
    fun setCustomRange(start: String, end: String) {
        if (start.isBlank() || end.isBlank()) return
        if (start > end) return
        customStart = start
        customEnd = end
        currentPeriod = StatsPeriods.CUSTOM
        _statsPeriod.value = StatsPeriods.CUSTOM
        currentOffset = 0
        _periodOffset.value = 0
        _customRange.value = start to end
        emitStatsForSelected()
    }

    /** 当前选中卡（或总览模式下当前勾选卡片）的交易日期范围（最早, 最晚）；无有效日期返回 null */
    fun selectedCardDateBounds(): Pair<String, String>? {
        val txns = if (statsOverviewMode) {
            val allIds = cardEntities.map { it.cardId }.toSet()
            val activeIds = overviewCardSelection?.intersect(allIds) ?: allIds
            cardEntities.filter { it.cardId in activeIds }.flatMap(::uiTransactionsForCard)
        } else {
            _allTransactions.value.orEmpty()
        }
        return allTimeSpan(txns).takeIf { it.first.isNotEmpty() && it.second.isNotEmpty() }
    }

    /** 当前统计视图正在展示的起止日期（用于点击日期直接预填自定义范围弹窗） */
    fun currentDisplayedDateRange(): Pair<String, String> =
        if (currentPeriod == StatsPeriods.ALL) selectedCardDateBounds() ?: ("" to "")
        else periodWindow(currentPeriod, currentOffset)

    /** 上一期/下一期（delta=±1），仅本周/本月/本年有意义 */
    fun shiftPeriod(delta: Int) {
        if (currentPeriod == StatsPeriods.CUSTOM || currentPeriod == StatsPeriods.ALL) return
        currentOffset += delta
        _periodOffset.value = currentOffset
        emitStatsForSelected()
    }

    /** 回到当前周期 */
    fun backToCurrentPeriod() {
        currentOffset = 0
        _periodOffset.value = 0
        emitStatsForSelected()
    }

    /** 设置是否保留调试日志（设置页开关） */
    fun setPlaybackHaptics(enabled: Boolean) {
        _playbackHaptics.value = enabled
        viewModelScope.launch(Dispatchers.IO) { repo.setPlaybackHaptics(enabled) }
    }

    fun setPlaybackSound(enabled: Boolean) {
        _playbackSound.value = enabled
        viewModelScope.launch(Dispatchers.IO) { repo.setPlaybackSound(enabled) }
    }

    fun setDebugMode(enabled: Boolean) {
        _debugMode.value = enabled
        viewModelScope.launch(Dispatchers.IO) { repo.setDebugMode(enabled) }
    }

    /** 设置地图页顶部当前行程的路线展示粒度 */
    fun setCurrentTripRouteDisplayMode(mode: CurrentTripRouteDisplayMode) {
        _currentTripRouteDisplayMode.value = mode
        viewModelScope.launch(Dispatchers.IO) { repo.setCurrentTripRouteDisplayMode(mode) }
    }

    private fun uiTransactionsForCard(card: CardEntity): List<UiTransaction> =
        cachedTxnsByCard[card.cardId]
            ?: enrichProtocols(canonicalByCard[card.cardId].orEmpty(), rawRecordsByCard[card.cardId].orEmpty())
                .toUiTransactions(card.cardType)
                .also { cachedTxnsByCard[card.cardId] = it }

    private fun emitStatsForSelected() {
        if (statsOverviewMode) {
            emitOverviewStats()
            return
        }
        _cardSpending.value = emptyList()
        val index = _selectedIndex.value ?: return
        val card = cardEntities.getOrNull(index) ?: return
        val txns = uiTransactionsForCard(card)
        emitStats(txns)
    }

    /** 某周期的日期窗口 [起, 止]，yyyy-MM-dd；全部或未设置的自定义返回空串 */
    private fun periodWindow(period: String, offset: Int): Pair<String, String> =
        periodWindow(period, offset, customStart, customEnd)

    fun getTransactionById(id: Int): UiTransaction? {
        return _allTransactions.value?.find { it.id == id }
    }


    fun saveFeedbackOverride(
        transaction: UiTransaction,
        prefix: String,
        code: String,
        type: String,
        line: String,
        station: String,
        locationCityCode: String,
        locationCityName: String,
        locationSource: FeedbackLocationSource,
        publish: Boolean,
        rawRecord: String? = null
    ) {
        if (_feedbackSaving.value == true) return
        _feedbackSaving.value = true
        toast(savingStatus(publish))
        viewModelScope.launch {
            // 本地落盘后即开始上传，与重导入/重建卡片并行
            var upload: Deferred<UploadResult>? = null
            try {
                val normalized = TransitOverrideRow(
                    prefix.trim(), code.trim(), type.trim(),
                    line.trim(), station.trim()
                )
                val standard = transaction.overrideStandard.ifBlank { "OVERRIDE" }
                // 上传时写明全部来源协议及 AID；本地覆盖仍按 standard 匹配
                val uploadStandard = uploadStandard(transaction, standard)
                val startedAt = SystemClock.elapsedRealtime()
                var mark = startedAt
                fun lap(step: String) {
                    val now = SystemClock.elapsedRealtime()
                    Log.d("OverrideSave", "$step: ${now - mark} ms")
                    mark = now
                }
                val result = withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val database = AppDatabase.get(context)
                    val snapshot = TransitOverrideStore.read(context)
                    val original = if (snapshot.originals.containsKey(normalized.mappingKey)) {
                        snapshot.originals[normalized.mappingKey]
                    } else {
                        database.transitDao().getDeviceByCode(normalized.deviceCode, normalized.type)
                    }
                    TransitOverrideStore.upsert(
                        context,
                        FeedbackOverride(
                            normalized,
                            standard,
                            publish,
                            locationCityCode,
                            locationCityName
                        ),
                        original
                    )
                    lap("store")
                    if (publish) {
                        upload = viewModelScope.async(Dispatchers.IO) {
                            FeedbackUploader.upload(
                                getApplication(), normalized, type.trim(), uploadStandard,
                                locationCityCode, locationCityName, locationSource, rawRecord
                            )
                        }
                    }
                    val summary = TransitOverrideImporter.importKey(context, normalized.mappingKey)
                    lap("import")
                    TransitData.reload()
                    lap("reload")
                    _overrideRows.postValue(TransitOverrideStore.list(context))
                    summary
                }
                rebuildAllCardsAndRefresh()
                lap("rebuild")
                Log.d("OverrideSave", "total: ${SystemClock.elapsedRealtime() - startedAt} ms")
                // 选中卡重建完即报成功；上传若仍在进行，结果稍后单独提示
                toast(statusWithUpload(result.message(), result.ok, upload))
                _feedbackSaving.value = false
                reportPendingUpload(upload) { toast(it) }
            } catch (e: Exception) {
                toast(statusWithUpload(
                    L10n.str(R.string.feedback_save_failed, e.message ?: L10n.str(R.string.unknown_error)), false, upload
                ))
                _feedbackSaving.value = false
                reportPendingUpload(upload) { toast(it) }
            } finally {
                _feedbackSaving.value = false
            }
        }
    }

    /**
     * 上传用 standard：每个来源协议都带读出它的 AID，如单协议 `TU:A000000632010105`，
     * 多钱包合并记录（CU+TU 等）`CU:A00000000386980701+TU:A000000632010105`。
     * 协议标签与 AID 均取自组成该交易的原始记录（每个已知 AID 都有标签）；没有来源时用 [fallback]。
     */
    private fun uploadStandard(transaction: UiTransaction, fallback: String): String =
        transaction.sources
            .mapNotNull { source ->
                source.selectedAid?.takeIf { it.isNotBlank() && source.protocol.isNotBlank() }
                    ?.let { "${source.protocol}:${it.uppercase(Locale.ROOT)}" }
            }
            .distinct().sorted()
            .joinToString("+")
            .ifEmpty { fallback }

    /** 只有勾选公开上传时才提示“上传” */
    private fun savingStatus(publish: Boolean) = StatusMessage(
        L10n.str(if (publish) R.string.feedback_saving else R.string.override_saving), AppToast.Kind.PROGRESS
    )

    /** 上传已完成则把结果拼在本地状态后，否则只返回本地状态；任一失败即按失败样式提示 */
    private suspend fun statusWithUpload(local: String, localOk: Boolean, upload: Deferred<UploadResult>?): StatusMessage {
        val uploaded = upload?.takeIf { it.isCompleted }?.await()
            ?: return StatusMessage(local, localOk)
        return StatusMessage(local + L10n.str(R.string.status_separator) + uploaded.message, localOk && uploaded.ok)
    }

    /** 上传在本地完成后仍未结束：等它完成再单独提示一次 */
    private suspend fun reportPendingUpload(upload: Deferred<UploadResult>?, post: (StatusMessage) -> Unit) {
        if (upload == null || upload.isCompleted) return
        val uploaded = upload.await()
        Log.d("OverrideSave", "upload reported after local save")
        post(StatusMessage(uploaded.message, uploaded.ok))
    }
    fun refreshOverrideRows() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { TransitOverrideStore.list(getApplication()) }
                .onSuccess { _overrideRows.postValue(it) }
            runCatching { TransitOverrideDuplicates.find(getApplication()) }
                .onSuccess { _overrideDuplicates.postValue(it) }
        }
    }

    fun updateOverride(
        oldKey: String,
        row: TransitOverrideRow,
        locationSource: FeedbackLocationSource,
        publish: Boolean = false
    ) {
        toast(savingStatus(publish))
        viewModelScope.launch {
            var upload: Deferred<UploadResult>? = null
            try {
                val startedAt = SystemClock.elapsedRealtime()
                var mark = startedAt
                fun lap(step: String) {
                    val now = SystemClock.elapsedRealtime()
                    Log.d("OverrideSave", "$step: ${now - mark} ms")
                    mark = now
                }
                val update = withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val database = AppDatabase.get(context)
                    val snapshot = TransitOverrideStore.read(context)
                    if (!snapshot.rows.containsKey(oldKey)) {
                        throw IllegalArgumentException(L10n.str(R.string.override_err_missing))
                    }
                    if (oldKey != row.mappingKey && snapshot.rows.containsKey(row.mappingKey)) {
                        throw IllegalArgumentException(L10n.str(R.string.override_err_exists))
                    }
                    val standard = snapshot.standards[oldKey]
                        ?: snapshot.standards[row.mappingKey]
                        ?: "OVERRIDE"
                    if (oldKey != row.mappingKey) {
                        database.withTransaction {
                            restoreOriginal(context, database.transitDao(), oldKey, snapshot)
                        }
                        TransitOverrideStore.remove(context, oldKey)
                    }
                    val latest = TransitOverrideStore.read(context)
                    val original = if (latest.originals.containsKey(row.mappingKey)) {
                        latest.originals[row.mappingKey]
                    } else {
                        database.transitDao().getDeviceByCode(row.deviceCode, row.type)
                    }
                    val locationCity = row.locationCityCode?.let { code ->
                        TransitData.cityOptions().firstOrNull { it.code == code }
                    }
                    TransitOverrideStore.upsert(
                        context,
                        FeedbackOverride(
                            row,
                            standard,
                            publish,
                            locationCity?.code,
                            locationCity?.name
                        ),
                        original
                    )
                    lap("store")
                    if (publish) {
                        upload = viewModelScope.async(Dispatchers.IO) {
                            FeedbackUploader.upload(
                                getApplication(), row, row.type, standard,
                                locationCity?.code, locationCity?.name, locationSource
                            )
                        }
                    }
                    // 改键时 restoreOriginal 可能改动其他类型的同编号行，需整表重放；否则只应用本行
                    val result = if (oldKey != row.mappingKey) {
                        TransitOverrideImporter.import(context)
                    } else {
                        TransitOverrideImporter.importKey(context, row.mappingKey)
                    }
                    lap("import")
                    TransitData.reload()
                    lap("reload")
                    _overrideRows.postValue(TransitOverrideStore.list(context))
                    _overrideDuplicates.postValue(TransitOverrideDuplicates.find(context))
                    lap("list+duplicates")
                    result
                }
                rebuildAllCardsAndRefresh()
                lap("rebuild")
                Log.d("OverrideSave", "total: ${SystemClock.elapsedRealtime() - startedAt} ms")
                toast(statusWithUpload(update.message(), update.ok, upload))
                reportPendingUpload(upload) { toast(it) }
            } catch (e: Exception) {
                toast(statusWithUpload(
                    L10n.str(R.string.override_save_failed, e.message ?: L10n.str(R.string.unknown_error)), false, upload
                ))
                reportPendingUpload(upload) { toast(it) }
            }
        }
    }

    fun deleteOverride(key: String) {
        toast(StatusMessage(L10n.str(R.string.override_deleting), AppToast.Kind.PROGRESS))
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val database = AppDatabase.get(context)
                    val snapshot = TransitOverrideStore.read(context)
                    if (!snapshot.rows.containsKey(key)) {
                        throw IllegalArgumentException(L10n.str(R.string.override_err_missing))
                    }
                    database.withTransaction {
                        restoreOriginal(context, database.transitDao(), key, snapshot)
                    }
                    TransitOverrideStore.remove(context, key)
                    TransitOverrideImporter.import(context)
                    TransitData.reload()
                    _overrideRows.postValue(TransitOverrideStore.list(context))
                    _overrideDuplicates.postValue(TransitOverrideDuplicates.find(context))
                }
                rebuildAllCardsAndRefresh()
                toast(StatusMessage(L10n.str(R.string.override_deleted), true))
            } catch (e: Exception) {
                toast(StatusMessage(
                    L10n.str(R.string.override_delete_failed, e.message ?: L10n.str(R.string.unknown_error)), false
                ))
            }
        }
    }

    /** 批量删除本地映射（重复项清理）：逐条恢复覆盖前条目，最后统一重导入、重建一次 */
    fun deleteOverrides(keys: Collection<String>) {
        if (keys.isEmpty()) return
        toast(StatusMessage(L10n.str(R.string.override_deleting), AppToast.Kind.PROGRESS))
        viewModelScope.launch {
            try {
                val removed = withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val database = AppDatabase.get(context)
                    var count = 0
                    for (key in keys) {
                        val snapshot = TransitOverrideStore.read(context)
                        if (!snapshot.rows.containsKey(key)) continue
                        database.withTransaction {
                            restoreOriginal(context, database.transitDao(), key, snapshot)
                        }
                        TransitOverrideStore.remove(context, key)
                        count++
                    }
                    TransitOverrideImporter.import(context)
                    TransitData.reload()
                    _overrideRows.postValue(TransitOverrideStore.list(context))
                    _overrideDuplicates.postValue(TransitOverrideDuplicates.find(context))
                    count
                }
                rebuildAllCardsAndRefresh()
                toast(StatusMessage(L10n.str(R.string.overrides_duplicates_deleted, removed), true))
            } catch (e: Exception) {
                toast(StatusMessage(
                    L10n.str(R.string.override_delete_failed, e.message ?: L10n.str(R.string.unknown_error)), false
                ))
            }
        }
    }

    private suspend fun restoreOriginal(
        context: Application,
        dao: com.example.nfctransit.data.db.TransitDao,
        key: String,
        snapshot: com.example.nfctransit.data.OverrideSnapshot
    ) {
        val row = snapshot.rows.getValue(key)
        val savedOriginal = if (snapshot.originals.containsKey(key)) {
            snapshot.originals[key]
        } else {
            // 旧版本未记录覆盖前状态时，以内置库为恢复源；找不到则说明该设备由 override 新增。
            deviceFromAsset(context, row.deviceCode, row.type)
        }
        val current = dao.getDeviceByCode(row.deviceCode, row.type)
        // 映射库重建后，保存的纠错快照可能持有已失效的外键；从当前资产补回原映射。
        val original = savedOriginal?.let { saved ->
            val referencesValid = dao.getCityById(saved.cityId) != null &&
                (saved.lineId == null || dao.getLineById(saved.lineId) != null) &&
                (saved.stationId == null || dao.getStationById(saved.stationId) != null)
            if (referencesValid) saved
            else deviceFromAsset(context, saved.deviceCode, saved.transitType)
                ?: current?.copy(lineId = null, stationId = null)
        }
        if (original != null && original.transitType != row.type) {
            // 旧版本可把公交行改成地铁行。撤销时删掉该覆盖，再按原类型恢复，避免重码冲突。
            dao.deleteDeviceByCode(row.deviceCode, row.type)
            val previous = dao.getDeviceByCode(original.deviceCode, original.transitType)
            if (previous == null) dao.insertDevice(original.copy(deviceId = 0))
            else dao.restoreDevice(original.copy(deviceId = previous.deviceId))
        } else if (original == null) {
            dao.deleteDeviceByCode(row.deviceCode, row.type)
        } else if (current != null) {
            // Asset/OTA 的 device_id 可能不同；只更新正在撤销的映射。
            dao.restoreDevice(original.copy(deviceId = current.deviceId))
        } else {
            dao.insertDevice(original.copy(deviceId = 0))
        }
    }

    private fun deviceFromAsset(context: Application, deviceCode: String, transitType: String): ReaderDeviceEntity? {
        val copy = File(context.cacheDir, "transit-asset-lookup.db")
        return try {
            context.assets.open("data/transit.db").use { input ->
                copy.outputStream().use { output -> input.copyTo(output) }
            }
            SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
                database.rawQuery(
                    "SELECT device_id, standard, device_code, city_id, line_id, station_id, " +
                        "transit_type, updated_at FROM reader_device " +
                        "WHERE device_code = ? AND transit_type = ?",
                    arrayOf(deviceCode, transitType)
                ).use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    fun nullableString(column: String): String? = cursor.getColumnIndexOrThrow(column)
                        .let { index -> if (cursor.isNull(index)) null else cursor.getString(index) }
                    fun nullableLong(column: String): Long? = cursor.getColumnIndexOrThrow(column)
                        .let { index -> if (cursor.isNull(index)) null else cursor.getLong(index) }
                    ReaderDeviceEntity(
                        deviceId = cursor.getLong(cursor.getColumnIndexOrThrow("device_id")),
                        standard = cursor.getString(cursor.getColumnIndexOrThrow("standard")),
                        deviceCode = cursor.getString(cursor.getColumnIndexOrThrow("device_code")),
                        cityId = cursor.getLong(cursor.getColumnIndexOrThrow("city_id")),
                        lineId = nullableLong("line_id"),
                        stationId = nullableLong("station_id"),
                        transitType = cursor.getString(cursor.getColumnIndexOrThrow("transit_type")),
                        updatedAt = nullableString("updated_at")
                    )
                }
            }
        } finally {
            copy.delete()
        }
    }


    /** 清除全部本地数据 */
    fun clearAllData() {
        cardEntities.clear()
        canonicalByCard.clear()
        rawRecordsByCard.clear()
        cardAppsByCard.clear()
        currentSessionNfcLog = emptyList()
        lastReadCount = 0
        _hasData.value = false
        _cards.value = emptyList()
        _selectedIndex.value = -1
        _selectedCard.value = null
        _selectedCardMetadata.value = UiCardMetadata()
        _selectedRawRecords.value = emptyList()
        _selectedCardApps.value = emptyList()
        _cardAdded.value = null
        _allTransactions.value = emptyList()
        _selectedCityDiscounts.value = emptyList()
        _filteredTransactions.value = emptyList()
        _nfcLog.value = emptyList()
        _topStations.value = emptyList()
        _topLines.value = emptyList()
        _dailySpending.value = emptyList()
        _categorySpending.value = emptyList()
        _citySpending.value = emptyList()
        _customChart.value = CustomChartData(_customChartConfig.value ?: CustomChartConfig())
        _homeWeeklySpending.value = emptyList()
        _homeWeekTotals.value = emptyMap()
        _statsSummary.value = StatsSummary(0.0, 0, 0.0)
        _debugMode.value = false  // DataStore 清空后恢复默认
        _cardSortMode.value = CardSortMode.MANUAL
        _cardSortAscending.value = false
        _playbackHaptics.value = true
        _playbackSound.value = true
        _currentTripRouteDisplayMode.value = CurrentTripRouteDisplayMode.ENDPOINTS_ONLY
        cachedTxnsByCard.clear()
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            UiCache.clearAll(ctx)
            RouteCacheStore(ctx.cacheDir).clearAll()
            repo.clearAll()
        }
    }

    /** 导出数据为 CSV */
    fun exportCsv(): String {
        val sb = StringBuilder()
        sb.appendLine(L10n.str(R.string.csv_header))
        for (t in _allTransactions.value.orEmpty()) {
            sb.appendLine(
                "${t.seq},${t.displayDateTime},${TransitLabels.type(t.transitType)},${t.lineName}," +
                "\"${t.stationName}\",${t.amountText},${t.balanceAfterText ?: "-"},${t.terminal}"
            )
        }
        return sb.toString()
    }

    /** 导出数据为 JSON（当前选中卡的渲染交易） */
    fun exportJson(): String {
        return com.google.gson.Gson().toJson(_allTransactions.value.orEmpty())
    }

    // ── 数据库导入 / 导出 ──

    /** 导出用户库（user_data.db）为单文件到用户所选位置 */
    suspend fun exportDatabase(uri: Uri) {
        withContext(Dispatchers.IO) { repo.exportDatabase(uri) }
    }

    /**
     * 导入数据库（设置页 / 首页空态共用）：在 viewModelScope 里跑，离开发起页面不会中断；
     * 进行中与结果提示由 MainActivity 统一显示。
     */
    fun importDatabase(uri: Uri) {
        if (_dbImporting.value == true) return
        _dbImporting.value = true
        toast(StatusMessage(L10n.str(R.string.import_old_progress), AppToast.Kind.PROGRESS))
        viewModelScope.launch {
            val status = try {
                StatusMessage(importDatabaseFrom(uri), true)
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: L10n.str(R.string.err_unsupported_format)
                StatusMessage(L10n.str(R.string.import_failed, detail), false)
            }
            _dbImportStatus.value = status
            toast(status)
            _dbImporting.value = false
        }
    }

    fun consumeDbImportStatus() {
        _dbImportStatus.value = null
    }

    /**
     * 自动识别 TripReader（card_table/tran_table）与本应用导出库（cards/…）两种格式，
     * 复制所选文件到缓存 → 去重合并 → 重载界面，返回结果文案。
     */
    private suspend fun importDatabaseFrom(uri: Uri): String = cardStateCoordinator.withRestoredState {
        val tmp = withContext(Dispatchers.IO) { copyUriToCache(uri) }
        val (summary, fromTripReader) = withContext(Dispatchers.IO) {
            try {
                if (repo.isTripReaderDatabase(tmp)) repo.importTripReaderDatabase(tmp) to true
                else repo.importDatabase(tmp) to false
            } finally {
                tmp.delete()
            }
        }
        restore()
        val parts = mutableListOf(
            L10n.plural(R.plurals.import_cards, summary.cards, summary.cards),
            L10n.plural(R.plurals.import_txns, summary.archive, summary.archive)
        )
        if (!fromTripReader) parts += L10n.plural(R.plurals.import_raw, summary.raw, summary.raw)
        if (summary.merged > 0) parts += L10n.plural(R.plurals.import_merged, summary.merged, summary.merged)
        L10n.str(R.string.import_done, parts.joinToString(L10n.str(R.string.list_separator)))
    }

    private fun copyUriToCache(uri: Uri): File {
        val app = getApplication<Application>()
        val tmp = File(app.cacheDir, "import_${System.currentTimeMillis()}.db")
        app.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output) }
        } ?: throw IOException(L10n.str(R.string.err_read_selected_file))
        return tmp
    }

    // ── 站名映射表在线更新 ──

    /**
     * 下载最新 transit.db 并替换本地站名映射表，成功后重载内存索引并刷新界面。
     * 下载或格式校验失败时原库保持不变。
     */
    fun refreshStationDbVersion() {
        viewModelScope.launch {
            _stationDbVersion.value = AppPreferences.getDbVersion(getApplication())
        }
    }

    fun consumeStationDbUpdateStatus() {
        _stationDbUpdateStatus.value = null
    }

    fun consumeCacheClearStatus() {
        _cacheClearStatus.value = null
    }

    fun updateStationDatabase() {
        if (_stationDbUpdating.value == true) return
        _stationDbUpdating.value = true
        _stationDbProgress.value = null
        toast(StatusMessage(L10n.str(R.string.station_db_updating), AppToast.Kind.PROGRESS))
        viewModelScope.launch {
            try {
                // 线路规则独立发布：尽力更新，失败保留现有规则、不影响站名库更新
                withContext(Dispatchers.IO) {
                    try {
                        LineRulesStore.update(getApplication())
                    } catch (e: Exception) {
                        Log.w("MainViewModel", "line_rules update failed", e)
                    }
                }
                val downloaded = withContext(Dispatchers.IO) {
                    StationDbUpdater.download(getApplication()) { _stationDbProgress.postValue(it) }
                }
                // 下载完成，进入校验/替换/重建阶段：进度未知
                _stationDbProgress.value = null
                val duplicates = try {
                    withContext(Dispatchers.IO) {
                        AppDatabase.replaceWithDownloaded(getApplication(), downloaded.file)
                        // 新库尚未叠加映射：先记下库本身的条目，供撤销恢复与重复检查
                        TransitOverrideDuplicates.captureOriginals(getApplication())
                        TransitOverrideImporter.import(getApplication())
                        TransitData.reload()
                        TransitOverrideDuplicates.find(getApplication())
                    }
                } finally {
                    downloaded.file.delete()
                }
                _overrideDuplicates.value = duplicates
                // 记录当前库版本：优先版本 sidecar，其次服务端 Last-Modified，最后本地时间
                val otaVersion = withContext(Dispatchers.IO) {
                    StationDbUpdater.downloadVersionString(getApplication())
                } ?: downloaded.lastModifiedMillis?.let { TransitDbVersion.formatTimestamp(it) }
                    ?: TransitDbVersion.formatTimestamp(System.currentTimeMillis())
                AppPreferences.setDbVersion(getApplication(), otaVersion)
                _stationDbVersion.value = otaVersion
                // 站名/线路 ID 可能已变 → 全部卡强制重解码并重建缓存（不能直接复用旧 canonical/UI 缓存）
                rebuildAllCardsAndRefresh()
                // 界面重建完成后再报成功，避免「提示已更新但界面还是旧站名」
                // 先取文案：设置页观察者会在赋值时同步消费并清空 LiveData
                val message = if (duplicates.isEmpty()) {
                    L10n.str(R.string.station_db_updated)
                } else {
                    L10n.str(R.string.station_db_updated_with_duplicates, duplicates.size)
                }
                _stationDbUpdateStatus.value = message
                toast(StatusMessage(message, true))
            } catch (e: Exception) {
                val message = L10n.str(R.string.station_db_update_failed, e.message.orEmpty())
                _stationDbUpdateStatus.value = message
                toast(StatusMessage(message, false))
            } finally {
                _stationDbUpdating.value = false
            }
        }
    }

    /**
     * 清理缓存：删除 UI 构建缓存和地图路线缓存。站名映射表仅在内置（asset）版本比当前库更新时才重置为内置版，
     * 否则保留当前版本（避免把较新的在线更新库回退成旧内置版）。随后全部卡片重解码刷新界面。
     * 不影响用户数据（卡片/交易/原始记录）。
     */
    fun clearCache() {
        if (_cacheClearing.value == true) return
        _cacheClearing.value = true
        toast(StatusMessage(L10n.str(R.string.cache_clearing), AppToast.Kind.PROGRESS))
        viewModelScope.launch {
            try {
                val ctx = getApplication<Application>()
                val assetVersion = TransitDbVersion.readAssetVersion(ctx)
                val activeVersion = AppPreferences.getDbVersion(ctx)
                val resetToAsset = TransitDbVersion.isNewer(assetVersion, activeVersion)
                withContext(Dispatchers.IO) {
                    UiCache.clearAll(ctx)
                    RouteCacheStore(ctx.cacheDir).clearAll()
                    // 同时清除路线服务"未开通"熔断，便于在控制台开通后重新探测
                    TransitRouteRepository.resetServiceBlock(ctx)
                    if (resetToAsset) {
                        AppDatabase.resetToAsset(ctx)
                        TransitOverrideDuplicates.captureOriginals(ctx)
                    }
                    TransitOverrideImporter.import(ctx)
                    TransitData.reload()
                }
                if (resetToAsset) {
                    AppPreferences.setDbVersion(ctx, assetVersion ?: "0")
                    _stationDbVersion.value = assetVersion ?: "0"
                }
                rebuildAllCardsAndRefresh()
                // 先取文案：设置页观察者会在赋值时同步消费并清空 LiveData
                val message = if (resetToAsset) {
                    L10n.str(R.string.cache_cleared_reset)
                } else {
                    L10n.str(R.string.cache_cleared_kept)
                }
                _cacheClearStatus.value = message
                toast(StatusMessage(message, true))
            } catch (e: Exception) {
                val message = L10n.str(R.string.cache_clear_failed, e.message.orEmpty())
                _cacheClearStatus.value = message
                toast(StatusMessage(message, false))
            } finally {
                _cacheClearing.value = false
            }
        }
    }

    // ── Private ──

    /** 从 canonical（镜像 archive）生成该卡的 UI 交易（名称按当前界面语言经 ID 解析） */
    private fun List<CanonicalTransaction>.toUiTransactions(cardType: String): List<UiTransaction> =
        mapIndexed { idx, c -> c.toUiTransaction(idx, cardType) }

    /**
     * 用 raw_records 反查 contentHash → 协议集合，回填 canonical.protocols（仅归档未合并出并集时兜底）：
     * 归档已按 (content_hash, protocol, sfi) 存全部变体并由 decodeArchive 合并，这里只补旧版单协议归档的数据。
     */
    private fun enrichProtocols(
        canonicals: List<CanonicalTransaction>,
        raws: List<RawRecord>
    ): List<CanonicalTransaction> {
        if (raws.isEmpty()) return canonicals
        val protocolsByHash = raws.groupBy { RecordDecoder.contentHash(it.hex) }
            .mapValues { (_, recs) -> recs.mapNotNull { it.protocol.ifBlank { null } }.distinct().toSet() }
        return canonicals.map { c ->
            if (c.protocols.isNotEmpty()) return@map c
            val union = protocolsByHash[c.identity].orEmpty()
            if (union.isNotEmpty() && union != setOf(c.protocol)) c.copy(protocols = union) else c
        }
    }

    /** 某张卡的发卡城市（首页卡包副标题、单卡页头部胶囊用）；解析不到返回 null */
    private fun primaryProtocolOf(cardType: String): String = CardProfiles.primaryProtocol(cardType)

    /** 卡片 UI 模型：卡号、尾号与主钱包余额取自卡上应用。 */
    private fun uiCard(card: CardEntity): UiCard = card.toUiCard(cardAppsByCard[card.cardId].orEmpty())

    /**
     * 需要单独展示的钱包余额（主钱包在前，主钱包余额取卡片最新余额）。
     * 只收与已列钱包币种不同的钱包（每币种一个）：同币种双钱包（岭南通+TU 等）只显示主钱包；
     * 多币种联名卡（澳门通/八达通 + TU）返回多项，界面并排等同展示。
     */
    fun walletBalances(cardId: String): List<WalletBalance> {
        val entity = cardEntities.firstOrNull { it.cardId == cardId } ?: return emptyList()
        val primary = primaryProtocolOf(entity.cardType)
        val byProtocol = linkedMapOf<String, Long>()
        uiCard(entity).balanceFen?.let { byProtocol[primary] = it }
        for (app in cardAppsByCard[cardId].orEmpty()) {
            val protocol = CardProfiles.protocolForAid(app.selectedAid)
            val fen = app.balanceFen ?: continue
            if (protocol.isEmpty() || protocol in byProtocol) continue
            val currency = CardProfiles.currencySymbol(protocol)
            if (byProtocol.keys.any { CardProfiles.currencySymbol(it) == currency }) continue
            byProtocol[protocol] = fen
        }
        return byProtocol.map { (protocol, fen) ->
            WalletBalance(protocol, applicationName(protocol) ?: protocol, fen)
        }
    }

    private fun buildCardMetadata(cardId: String, cardType: String, card: UiCard): UiCardMetadata {
        val records = rawRecordsByCard[cardId].orEmpty()
        val primaryProtocol = primaryProtocolOf(cardType)
        val apps = cardAppsByCard[cardId].orEmpty()
        val ecSelect = apps.firstOrNull { it.selectedAid.equals(CardProfiles.TU_EC_AID, true) }?.selectResp
        val primary = com.example.nfctransit.data.CardMetadataParser.parse(primaryProtocol, records, ecSelect)
        // 双协议卡的 TU 应用：有 TU 原始记录或卡上有 TU 应用（导入卡可能只有应用卡号）时展示
        val hasTuApp = records.any { it.protocol == "TU" } ||
            apps.any { CardProfiles.protocolForAid(it.selectedAid) == "TU" }
        val second = if (cardType in CardProfiles.DUAL_TU_TYPES && hasTuApp) {
            com.example.nfctransit.data.CardMetadataParser.parse("TU", records, ecSelect)
        } else null
        // TU 卡号：单协议 TU 为主卡号，双协议卡（YCT/SZT/CU）为第二卡号；其 IIN 可定位发卡机构。
        val tuCardNumber = (if (primaryProtocol == "TU") card.cardNumber else card.secondCardNumber)
            ?.takeIf { it.isNotBlank() }
        val tuIssuer = tuCardNumber?.let(TransitData::cardIssuerCode)

        /**
         * 城市码候选按可靠性排列，只取映射库能识别的城市。
         * 发卡城市码本身是标准城市码时直接取该城市，不走冲突别名（如 TU 2900 被佛山数据引用为别名）：
         * institutionCity 传入代码本身，[TransitData.resolveCityCode] 即保留标准码。
         */
        fun issuerCityZh(code: String, protocol: String): String =
            TransitData.cityZh(code, protocol, institutionCity = code)
        fun cityOf(vararg candidates: Pair<String, String>?): String? = candidates.filterNotNull()
            .firstOrNull { (code, protocol) -> code.length == 4 && issuerCityZh(code, protocol) != code }
            ?.let { (code, protocol) -> TransitLabels.city(issuerCityZh(code, protocol)) }

        fun appInfo(protocol: String, metadata: ApplicationMetadata, cardNumber: String?): UiApplicationInfo {
            val issuer = metadata.issuer ?: tuIssuer.takeIf { protocol == "TU" }
            return UiApplicationInfo(
                protocol = protocol,
                name = applicationName(protocol),
                cardNumber = cardNumber?.takeIf { it.isNotBlank() },
                issuerCity = cityOf(
                    metadata.cityCode?.let { it to protocol },
                    tuIssuer?.takeIf { protocol == "TU" }?.takeLast(4)?.let { it to "TU" },
                    metadata.issuer?.takeIf { protocol == "LNT" }?.takeLast(4)?.let { it to "LNT" }
                ),
                metadata = metadata.copy(issuer = issuer),
                balance = apps.firstOrNull {
                    it.balanceFen != null && CardProfiles.protocolForAid(it.selectedAid) == protocol
                }?.balanceFen?.let { "${CardProfiles.currencySymbol(protocol)}${String.format(Locale.getDefault(), "%.2f", it / 100.0)}" },
                octopusBalanceOffset = apps.firstOrNull { it.selectedAid == OctopusReader.SYSTEM_CODE }
                    ?.takeIf { protocol == CardProfiles.OCTOPUS.cardType }
                    ?.let { OctopusReader.effectiveOffset(it.balanceOffset) }
            )
        }

        // 联名卡上的八达通（主卡型为 ISO 侧时作附加应用；卡号 = IDm）
        val octopus = apps.firstOrNull { it.selectedAid == OctopusReader.SYSTEM_CODE }
            ?.takeIf { primaryProtocol != CardProfiles.OCTOPUS.cardType }
            ?.let { appInfo(CardProfiles.OCTOPUS.cardType, ApplicationMetadata(), it.appCardNumber) }
        val applications = listOfNotNull(
            appInfo(primaryProtocol, primary, card.cardNumber),
            second?.let { appInfo("TU", it, tuCardNumber) },
            octopus
        )
        return UiCardMetadata(
            issuerCity = applications.firstNotNullOfOrNull { it.issuerCity },
            appProtocols = appProtocolsOf(primaryProtocol, apps, records),
            applications = applications
        )
    }

    /** 首页卡面：卡上全部可用应用的协议（与卡片信息页「卡片类型」一致） */
    fun appProtocols(cardId: String): List<String> {
        val entity = cardEntities.firstOrNull { it.cardId == cardId } ?: return emptyList()
        return appProtocolsOf(
            primaryProtocolOf(entity.cardType),
            cardAppsByCard[cardId].orEmpty(),
            rawRecordsByCard[cardId].orEmpty()
        )
    }

    /** 卡上全部可用应用：主应用在前，其余按应用快照/原始记录出现顺序；PSE 等目录不计入。 */
    private fun appProtocolsOf(
        primaryProtocol: String,
        apps: List<CardAppEntity>,
        records: List<RawRecord>
    ): List<String> = (listOf(primaryProtocol) +
        apps.map { CardProfiles.protocolForAid(it.selectedAid) } +
        records.map { it.protocol })
        .filter { it.isNotBlank() }
        .distinct()

    /** 应用分区标题：卡名不翻译；TU 为标准名，随界面语言。 */
    private fun applicationName(protocol: String): String? = when (protocol) {
        "LNT" -> "岭南通"
        "SZT" -> "深圳通"
        "CU" -> "数字城市一卡通"
        "MPASS" -> "澳门通"
        "WHT" -> "武汉通"
        "OCTOPUS" -> "八达通"
        "TU" -> L10n.str(R.string.standard_tunion)
        else -> null
    }

    /** 深浅色切换后（Activity 重建、ViewModel 保留）按新色板重算卡片强调色与总览图表色 */
    fun refreshThemeColors() {
        val card = _selectedCard.value
        _mainAccent.value = if (card != null) {
            Palette.accentFor(card.gradientStartColor).toLong() and 0xFFFFFFFFL
        } else {
            Palette.ACCENT.toLong() and 0xFFFFFFFFL
        }
        if (cardEntities.isNotEmpty()) {
            _cardChartColors.value = cardChartColorsMap()
            if (statsOverviewMode) emitOverviewStats()
        }
    }

    private fun emitCardData(cardId: String) {
        val entity = cardEntities.firstOrNull { it.cardId == cardId } ?: return
        val card = uiCard(entity)
        val cardType = entity.cardType
        val txns = uiTransactionsForCard(entity)
        _selectedCard.value = card
        _selectedCardMetadata.value = buildCardMetadata(cardId, cardType, card)
        _selectedRawRecords.value = rawRecordsByCard[cardId].orEmpty()
        _selectedCardApps.value = cardAppsByCard[cardId].orEmpty()
        _mainAccent.value = Palette.accentFor(card.gradientStartColor).toLong() and 0xFFFFFFFFL
        _cardChartColors.value = cardChartColorsMap()
        _allTransactions.value = txns
        _selectedCityDiscounts.value = buildCityDiscountUis(cardId, txns)
        _filteredTransactions.value = filterTransactions(txns, _currentFilter.value ?: emptySet(), _searchQuery.value ?: "")
        _nfcLog.value = currentSessionNfcLog
        if (statsOverviewMode) {
            emitOverviewStats()
        } else {
            resolveStatsCurrency(cardId, cardType, txns)
            emitStats(txns)
        }
        emitHomeWeekly(txns)
    }

    /**
     * 首页城市优惠展示数据：按 DiscountRegistry 配置解析卡内月累乘统计。
     * 共用同一份统计记录的方案（stats 配置相等，如广州/佛山）归为一组：
     * 组内任一城市有交易 && 统计当月有效 → 整组所有城市一起展示（广佛共用一条记录、政策并行展示）；
     * 每组只解析一次。来源全部限定 AID 的方案（天府通）记录本身即证明卡属该城，不要求同城交易。
     */
    private fun buildCityDiscountUis(cardId: String, txns: List<UiTransaction>): List<CityDiscountUi> {
        if (txns.isEmpty()) return emptyList()
        val records = rawRecordsByCard[cardId].orEmpty()
        val out = mutableListOf<CityDiscountUi>()
        for ((spec, groupSchemes) in DiscountRegistry.schemes.groupBy { it.stats }) {
            val cardSpecific = spec.sources.isNotEmpty() && spec.sources.all { it.aid != null }
            val groupHasRide = cardSpecific || groupSchemes.any { scheme ->
                txns.any { it.cityName.startsWith(scheme.cityZh) }
            }
            if (!groupHasRide) continue
            val acc = RecordDecoder.parseMonthAccumulation(records, spec)
            val fen = usableMonthlyFen(acc) ?: continue
            val label = monthLabel(acc)
            groupSchemes.forEach { out.add(CityDiscountUi(it.cityZh, fen, label)) }
        }
        return out
    }

    /** 月累乘的本月有效性：统计/刷新月份与当前月份一致才采用（卡不跨月主动清零） */
    private fun usableMonthlyFen(acc: MonthlyAccumulation?): Long? {
        val a = acc ?: return null
        val m = a.month ?: return null
        val now = Calendar.getInstance()
        val current = now.get(Calendar.YEAR) * 100 + (now.get(Calendar.MONTH) + 1)
        return if (m == current) a.totalFen else null
    }

    /** 统计月份 → "2026-08"；无数据返回 null */
    private fun monthLabel(acc: MonthlyAccumulation?): String? {
        val m = acc?.month ?: return null
        return "${m / 100}-${String.format("%02d", m % 100)}"
    }

    /** 按当前统计周期与偏移从交易记录重算并发布统计（每次展示都重算，避免持久化旧快照过期） */
    private fun emitStats(txns: List<UiTransaction>) {
        val (start, end) = periodWindow(currentPeriod, currentOffset)
        val periodTxns = if (currentPeriod == StatsPeriods.ALL) {
            val (spanStart, spanEnd) = allTimeSpan(txns)
            _periodRange.value = if (spanStart.isEmpty()) L10n.str(R.string.stats_all_time)
                else formatPeriodRange(spanStart, spanEnd)
            txns
        } else if (start.isEmpty()) {
            _periodRange.value = ""
            txns
        } else {
            _periodRange.value = formatPeriodRange(start, end)
            txns.filter { it.date in start..end }
        }
        val classification = classifyTransactionsForStats(txns)
        _cardSpending.value = emptyList()
        _topStations.value = computeTopStations(periodTxns, classification)
        _topLines.value = computeTopLines(periodTxns, classification)
        // 金额类统计只统计所选币种；次数/排行不涉及金额，仍用全部交易
        val currency = _statsCurrency.value ?: "¥"
        val moneyTxns = periodTxns.filter { it.currency == currency }
        val rawConfig = _customChartConfig.value ?: CustomChartConfig()
        val config = if (rawConfig.dimension == StatsDimension.CARD) rawConfig.copy(dimension = StatsDimension.DATE) else rawConfig
        _dailySpending.value = computeDailySpending(moneyTxns, currentPeriod, start, end).map { it.copy(currency = currency) }
        _categorySpending.value = computeCategorySpending(moneyTxns).map { it.copy(currency = currency) }
        _citySpending.value = computeCitySpending(moneyTxns).map { it.copy(currency = currency) }
        _customChart.value = computeCustomChart(periodTxns, config, currency, start, end, classification)
        _statsSummary.value = computeStatsSummary(moneyTxns, periodTxns, start, end, classification).copy(currency = currency)
    }

    /** 多卡总览统计：逐卡独立分类后再合并，保留每笔交易所属卡用于多色占比条、堆叠柱、卡片环形图与 CARD 维度 */
    private fun emitOverviewStats() {
        val uiCards = cardEntities.map(::uiCard)
        val colors = assignCardChartColors(uiCards, Palette.isDark)
        _cardChartColors.value = colors

        val allIds = uiCards.map { it.id }.toSet()
        val activeIds = overviewCardSelection?.intersect(allIds) ?: allIds
        _overviewSelectedCardIds.value = activeIds

        val included = cardEntities.zip(uiCards)
            .filter { (entity, _) -> entity.cardId in activeIds }
            .map { (entity, card) ->
                CardTransactions(
                    card = card,
                    txns = uiTransactionsForCard(entity),
                    chartColor = colors[card.id] ?: Palette.ACCENT
                )
            }

        val combinedTxns = included.flatMap { it.txns }
        val classification = classifyMultiCardTransactionsForStats(included.map { it.txns })

        val totals = combinedTxns.spendingByCurrency()
        val currencies = (listOf("¥").filter { it in totals } + totals.keys).distinct()
        _statsCurrencies.value = currencies
        val currency = overviewStatsCurrency?.takeIf { it in currencies }
            ?: "¥".takeIf { it in totals || totals.isEmpty() }
            ?: totals.maxByOrNull { it.value }!!.key
        _statsCurrency.value = currency

        val (start, end) = periodWindow(currentPeriod, currentOffset)
        val periodFilter: (UiTransaction) -> Boolean = when {
            currentPeriod == StatsPeriods.ALL || start.isEmpty() -> { _ -> true }
            else -> { t -> t.date in start..end }
        }
        val periodCardTxns = included.map { ct -> ct.copy(txns = ct.txns.filter(periodFilter)) }
        val periodTxns = periodCardTxns.flatMap { it.txns }
        val cardMetaByTxn = buildCardMetaMap(periodCardTxns)

        _periodRange.value = when {
            currentPeriod == StatsPeriods.ALL -> {
                val (spanStart, spanEnd) = allTimeSpan(combinedTxns)
                if (spanStart.isEmpty()) L10n.str(R.string.stats_all_time)
                else formatPeriodRange(spanStart, spanEnd)
            }
            start.isEmpty() -> ""
            else -> formatPeriodRange(start, end)
        }

        val moneyTxns = periodTxns.filter { it.currency == currency }
        val cardOrder = included.map { it.card.id }
        _cardSpending.value = computeCardSpending(periodCardTxns, currency)
        _topStations.value = computeTopStations(periodTxns, classification, cardMetaByTxn, cardOrder)
        _topLines.value = computeTopLines(periodTxns, classification, cardMetaByTxn, cardOrder)
        _dailySpending.value = computeDailySpending(
            moneyTxns, currentPeriod, start, end, cardMetaByTxn, cardOrder
        ).map { it.copy(currency = currency) }
        _categorySpending.value = computeCategorySpending(moneyTxns, cardMetaByTxn).map { it.copy(currency = currency) }
        _citySpending.value = computeCitySpending(moneyTxns, cardMetaByTxn).map { it.copy(currency = currency) }
        _customChart.value = computeCustomChart(
            periodTxns,
            _customChartConfig.value ?: CustomChartConfig(),
            currency,
            start,
            end,
            classification,
            cardMetaByTxn
        )
        _statsSummary.value = computeStatsSummary(moneyTxns, periodTxns, start, end, classification).copy(currency = currency)
    }

    /** 展示层合并（identity + 时间/金额/终端号/类型），内容不同但同一笔跨应用交易也只显示一条。 */
    private fun filterTransactions(
        txns: List<UiTransaction>,
        selected: Set<String>,
        query: String
    ): List<UiTransaction> {
        var result = if (selected.isEmpty()) txns else txns.filter { it.transitType in selected }
        val q = query.trim()
        if (q.isNotEmpty()) result = result.filter { it.matchesSearch(q) }
        return result
    }

    /** 全文搜索：查询按空白分词，每个词都要命中（AND），可组合条件（如「前海湾 地铁」）；
     *  索引覆盖中英站/线/城市名、设备码、原始 hex、终端、协议、时间、金额。 */
    private fun UiTransaction.matchesSearch(query: String): Boolean {
        val tokens = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val haystack = buildString {
            append(displayDateTime).append(' ')
            append(date).append(' ').append(time).append(' ')
            append(stationName).append(' ')
            append(cityName).append(' ')
            append(lineName).append(' ')
            append(transitType).append(' ')
            append(TransitLabels.type(transitType)).append(' ')
            append(TransitLabels.city(cityName)).append(' ')
            append(amountText).append(' ')
            append(balanceAfterText.orEmpty()).append(' ')
            append(hex).append(' ')
            append(journeyHex.orEmpty()).append(' ')
            append(protocols.joinToString(" ")).append(' ')
            append(terminal).append(' ')
            append(deviceCode.orEmpty()).append(' ')
            // 双语站/线/城市名：搜索时中英文都能命中（界面只显示当前语言的名字）
            TransitData.resolutionFor(lineId, stationId)?.let { r ->
                append(r.cityName).append(' ')
                append(r.cityNameEn.orEmpty()).append(' ')
                append(r.lineName.orEmpty()).append(' ')
                append(r.lineNameEn.orEmpty()).append(' ')
                append(r.stationName.orEmpty()).append(' ')
                append(r.stationNameEn.orEmpty()).append(' ')
            }
        }
        return tokens.all { haystack.contains(it, ignoreCase = true) }
    }

    /** 在日期字符串上增加天数，返回 "yyyy-MM-dd" */
    private fun addDays(date: String, days: Int): String {
        return try {
            val cal = Calendar.getInstance().apply { time = dayFmt.parse(date)!! }
            cal.add(Calendar.DAY_OF_YEAR, days)
            dayFmt.format(cal.time)
        } catch (e: Exception) {
            date
        }
    }

    /** 显示语言切换后，按 ID 重新解析当前卡的站名/线路名并刷新界面（名称由 ID 在映射时解析） */
    fun reloadDisplayLanguage() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                TransitOverrideImporter.import(getApplication())
                TransitData.reload()
            }
            // 已构建的 UI 交易名按旧语言缓存 → 全部丢弃，让 emit 按当前语言从 canonical 重派生
            cachedTxnsByCard.clear()
            val cardId = cardEntities.getOrNull(_selectedIndex.value ?: -1)?.cardId ?: return@launch
            emitCardData(cardId)
        }
    }

    private fun cardDisplayName(
        profile: CardProfile,
        cardNumber: String,
        secondCardNumber: String
    ): String {
        if (profile.cardType == CardProfiles.UNKNOWN.cardType) return L10n.str(R.string.card_unknown_name)
        // 八达通卡号为 IDm，不能按 IIN 前缀匹配卡名
        if (profile.cardType == CardProfiles.OCTOPUS.cardType) return "八达通"
        sequenceOf(cardNumber, secondCardNumber)
            .filter { it.isNotEmpty() }
            .mapNotNull(TransitData::cardName)
            .firstOrNull()
            ?.let { return it }

        return when {
            profile.cardType == "MPASS" -> "澳门通"
            profile.cardType == "WHT" -> "武汉通"
            profile.name.contains("深圳通") -> "深圳通"
            profile.name.contains("岭南通") || profile.name.contains("羊城通") -> "岭南通"
            profile.name.contains("苏州") -> "苏州通"
            profile.cardType == "TFT" -> "天府通"
            profile.name.contains("数字城市") || profile.cardType == "CU" -> "数字城市一卡通"
            profile.name.contains("交通联合") -> "交通联合卡"
            else -> profile.name.take(8)
        }
    }

    /** 卡面马卡龙调色板，新卡按顺序分配一个未被占用的颜色 */
    private val cardPalette: List<Pair<Long, Long>> = CardPalette.colors

    /** 为新卡挑一个尚未被现有卡片使用的颜色 */
    private fun nextCardColor(): Pair<Long, Long> {
        val used = (_cards.value ?: emptyList()).map { it.gradientStartColor }.toSet()
        for (color in cardPalette) {
            if (color.first !in used) return color
        }
        // 颜色用尽后按顺序循环
        return cardPalette[(_cards.value?.size ?: 0) % cardPalette.size]
    }

    /** 删除某张卡及其全部数据 */
    fun deleteCard(index: Int) {
        val list = _cards.value ?: return
        if (index !in list.indices) return
        val cardId = cardEntities.getOrNull(index)?.cardId ?: return
        cardEntities.removeAt(index)
        canonicalByCard.remove(cardId)
        rawRecordsByCard.remove(cardId)
        cardAppsByCard.remove(cardId)
        cachedTxnsByCard.remove(cardId)
        val updated = cardEntities.map(::uiCard)
        _cards.value = updated
        if (updated.isEmpty()) {
            _hasData.value = false
            _selectedIndex.value = -1
            _selectedCard.value = null
            _selectedCardMetadata.value = UiCardMetadata()
            _selectedRawRecords.value = emptyList()
        _selectedCardApps.value = emptyList()
            _cardAdded.value = null
            _allTransactions.value = emptyList()
            _selectedCityDiscounts.value = emptyList()
            _filteredTransactions.value = emptyList()
            _nfcLog.value = emptyList()
            _topStations.value = emptyList()
            _topLines.value = emptyList()
            _dailySpending.value = emptyList()
            _categorySpending.value = emptyList()
            _citySpending.value = emptyList()
            _customChart.value = CustomChartData(_customChartConfig.value ?: CustomChartConfig())
            _homeWeeklySpending.value = emptyList()
            _homeWeekTotals.value = emptyMap()
            _statsSummary.value = StatsSummary(0.0, 0, 0.0)
        } else {
            selectCardByIndex(index.coerceAtMost(updated.size - 1))
        }
        viewModelScope.launch(Dispatchers.IO) {
            UiCache.delete(getApplication(), cardId)
            repo.deleteCard(cardId)
        }
    }

    private fun computeTopStations(
        uiTxns: List<UiTransaction>,
        classification: StatsClassification,
        cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
        cardOrder: List<String> = emptyList()
    ): List<StationStat> = computeTopStationsForStats(uiTxns, classification, cardMetaByTxn, cardOrder)

    private fun computeTopLines(
        uiTxns: List<UiTransaction>,
        classification: StatsClassification,
        cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
        cardOrder: List<String> = emptyList()
    ): List<LineStat> = computeTopLinesForStats(uiTxns, classification, cardMetaByTxn, cardOrder)

    /**
     * 日均消费分母：窗口内从起点到今天（含今天）的天数，把没有消费（金额 0）的日期也算上；
     * 过去周期（offset != 0）整段都在今天之前，取整个窗口；无窗口时回退到有记录的天数。
     */
    private fun computeStatsSummary(
        moneyTxns: List<UiTransaction>,
        periodTxns: List<UiTransaction>,
        winStart: String,
        winEnd: String,
        classification: StatsClassification
    ): StatsSummary {
        val dayCount = summaryDayCount(periodTxns, winStart, winEnd, dayFmt.format(Date()))
        return computeStatsSummaryForStats(moneyTxns, periodTxns, dayCount, classification)
    }

    /** 分类开销：按交通类型聚合有金额的支出（排除充值 +¥ 与 0 金额旅程事件），按金额降序 */
    private fun computeCategorySpending(
        uiTxns: List<UiTransaction>,
        cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap()
    ): List<CategorySpending> = computeCategorySpendingForStats(uiTxns, cardMetaByTxn)

    /** 城市开销：按城市聚合有金额的支出（排除充值 +¥ 与 0 金额旅程事件），按金额降序 */
    private fun computeCitySpending(
        uiTxns: List<UiTransaction>,
        cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap()
    ): List<CategorySpending> = computeCitySpendingForStats(uiTxns, L10n.str(R.string.unknown), cardMetaByTxn)

    private fun computeDailySpending(
        uiTxns: List<UiTransaction>,
        period: String,
        winStart: String,
        winEnd: String,
        cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
        cardOrder: List<String> = emptyList()
    ): List<DailySpending> = computeDailySpendingForPeriod(
        uiTxns = uiTxns,
        period = period,
        winStart = winStart,
        winEnd = winEnd,
        today = dayFmt.format(Date()),
        weekdayLabel = ::weekdayLabel,
        dayOfMonthLabel = { d -> L10n.str(R.string.stats_day_of_month, d) },
        shortMonthLabel = ::shortMonthLabel,
        yearMonthPopupLabel = ::yearMonthPopupLabel,
        cardMetaByTxn = cardMetaByTxn,
        cardOrder = cardOrder
    )

    /** 根据日期（"yyyy-MM-dd"）返回星期几标签（中文 "周一"，英文 "Mon"） */
    private fun weekdayLabel(date: String): String {
        return try {
            SimpleDateFormat("EEE", AppLanguage.locale()).format(dayFmt.parse(date)!!)
        } catch (e: Exception) {
            date.substring(5)
        }
    }

    /** 月份标签（1..12；中文 "1月"，英文 "Jan"） */
    private fun shortMonthLabel(month: Int): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.MONTH, month - 1)
        }
        return SimpleDateFormat("MMM", AppLanguage.locale()).format(cal.time)
    }

    /** 跨年月份气泡标签（如中文 "2025年3月"，英文 "Mar 2025"） */
    private fun yearMonthPopupLabel(year: Int, month: Int): String {
        val locale = AppLanguage.locale()
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
        }
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "yyyyMMM")
        return SimpleDateFormat(pattern, locale).format(cal.time)
    }
}

internal fun computeTopStationsForStats(
    uiTxns: List<UiTransaction>,
    classification: StatsClassification = classifyTransactionsForStats(uiTxns),
    cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
    cardOrder: List<String> = emptyList()
): List<StationStat> {
    // 0 元进/出站及 0 元公交乘车均代表一次车站访问，纳入最常去车站统计；排除充值、票务处理及零售消费。
    val counts = mutableMapOf<Pair<String, String>, Int>()
    val trackCards = cardMetaByTxn.isNotEmpty()
    val perKeyCard = if (trackCards) mutableMapOf<Pair<String, String>, MutableMap<String, Int>>() else null
    val metaById = if (trackCards) mutableMapOf<String, CardChartMeta>() else null
    val cardRank = if (trackCards) cardOrder.withIndex().associate { it.value to it.index } else emptyMap()

    for (t in uiTxns) {
        if (!classification.countsAsStationVisit(t)) continue
        val name = t.stationName
        if (name.isNotEmpty() && name != "未知" &&
            !name.startsWith("轨道交通") && !name.startsWith("公共交通") && !name.startsWith("广州公交")) {
            val key = t.cityName to name
            counts[key] = (counts[key] ?: 0) + 1
            if (trackCards) {
                val meta = cardMetaByTxn[t]
                if (meta != null) {
                    metaById!![meta.cardId] = meta
                    val bucket = perKeyCard!!.getOrPut(key) { mutableMapOf() }
                    bucket[meta.cardId] = (bucket[meta.cardId] ?: 0) + 1
                }
            }
        }
    }
    val max = counts.values.maxOrNull() ?: 1
    return counts.entries.sortedByDescending { it.value }
        .take(5)
        .map { (key, count) ->
            val breakdown = if (!trackCards) emptyList() else {
                perKeyCard!![key].orEmpty().entries
                    .filter { it.value > 0 }
                    .sortedBy { cardRank[it.key] ?: Int.MAX_VALUE }
                    .mapNotNull { (cardId, c) ->
                        val meta = metaById!![cardId] ?: return@mapNotNull null
                        CardCountSegment(cardId, meta.label, c, meta.color)
                    }
            }
            StationStat(key.second, count, count.toFloat() / max, key.first, breakdown)
        }
}

internal fun computeTopLinesForStats(
    uiTxns: List<UiTransaction>,
    classification: StatsClassification = classifyTransactionsForStats(uiTxns),
    cardMetaByTxn: Map<UiTransaction, CardChartMeta> = emptyMap(),
    cardOrder: List<String> = emptyList()
): List<LineStat> {
    // 以 (城市, 线路) 为 key：不同城市的同名线路（如多地都有"1号线"）分开统计
    val counts = mutableMapOf<Pair<String, String>, Int>()
    val colors = mutableMapOf<Pair<String, String>, String?>()
    val trackCards = cardMetaByTxn.isNotEmpty()
    val perKeyCard = if (trackCards) mutableMapOf<Pair<String, String>, MutableMap<String, Int>>() else null
    val metaById = if (trackCards) mutableMapOf<String, CardChartMeta>() else null
    val cardRank = if (trackCards) cardOrder.withIndex().associate { it.value to it.index } else emptyMap()

    for (t in uiTxns) {
        if (!classification.countsAsRide(t)) continue
        val lineName = t.lineName
        if (lineName.isNotEmpty() && lineName != "—" && lineName != "未知") {
            val key = t.cityName to lineName
            counts[key] = (counts[key] ?: 0) + 1
            // 记录该线路颜色（首个非空值，供药丸着色）
            if (colors[key] == null && !t.lineColor.isNullOrBlank()) colors[key] = t.lineColor
            if (trackCards) {
                val meta = cardMetaByTxn[t]
                if (meta != null) {
                    metaById!![meta.cardId] = meta
                    val bucket = perKeyCard!!.getOrPut(key) { mutableMapOf() }
                    bucket[meta.cardId] = (bucket[meta.cardId] ?: 0) + 1
                }
            }
        }
    }
    val max = counts.values.maxOrNull() ?: 1
    return counts.entries.sortedByDescending { it.value }
        .take(5)
        .map { (key, count) ->
            val breakdown = if (!trackCards) emptyList() else {
                perKeyCard!![key].orEmpty().entries
                    .filter { it.value > 0 }
                    .sortedBy { cardRank[it.key] ?: Int.MAX_VALUE }
                    .mapNotNull { (cardId, c) ->
                        val meta = metaById!![cardId] ?: return@mapNotNull null
                        CardCountSegment(cardId, meta.label, c, meta.color)
                    }
            }
            LineStat(key.second, count, count.toFloat() / max, key.first, colors[key], breakdown)
        }
}

internal fun computeStatsSummaryForStats(
    moneyTxns: List<UiTransaction>,
    periodTxns: List<UiTransaction>,
    dayCount: Int,
    classification: StatsClassification = classifyTransactionsForStats(periodTxns)
): StatsSummary {
    val totalSpending = moneyTxns.filter {
        !it.amountText.startsWith("+") && it.typeHex != "02" && it.amountYuan > 0
    }.sumOf { it.amountYuan }
    val rideCount = periodTxns.count { classification.countsAsRide(it) }
    val safeDays = dayCount.coerceAtLeast(1)
    return StatsSummary(totalSpending, rideCount, totalSpending / safeDays)
}

/** 可能与八达通同卡（联名卡）的 ISO 侧卡型：读完后再短暂轮询 FeliCa。 */
private val OCTOPUS_COMBO_ISO_TYPES = setOf("TU", "SZT")
/** 联名卡第二阶段只轮询另一种技术的时长；普通 TU/深圳通卡读完后最多多等这么久才保存。 */
private const val COMBO_WINDOW_MS = 1200L
/** 恢复全技术轮询后屏蔽本次已读标签的时长。 */
private const val COMBO_SUPPRESS_MS = 3000L

/** 一次性提示：文案 + 样式（决定提示条图标、颜色与是否常驻） */
data class StatusMessage(val text: String, val kind: AppToast.Kind) {
    constructor(text: String, ok: Boolean) : this(text, if (ok) AppToast.Kind.SUCCESS else AppToast.Kind.ERROR)
}
