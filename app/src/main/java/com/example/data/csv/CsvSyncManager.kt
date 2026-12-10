package com.example.data.csv

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.model.ClassGroup
import com.example.model.DataFetchMode
import com.example.model.DefaultSchoolData
import com.example.model.PeriodSchedule
import com.example.model.SubjectColorDefaults
import com.example.model.formatEventText
import com.example.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

class CsvSyncManager(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("csv_sync_prefs", Context.MODE_PRIVATE)
    private val syncMutex = Mutex()
    var onDataUpdated: (() -> Unit)? = null

    private val httpClient = OkHttpClient.Builder()
        .cache(null)
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 20
        })
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    companion object {
        const val INTERVAL_60_MINUTES_MILLIS = 60L * 60 * 1000
        const val INTERVAL_WEEK_MILLIS = 7L * 24 * 60 * 60 * 1000
        const val INTERVAL_DAY_MILLIS = 24L * 60 * 60 * 1000

        const val KEY_DATA_FETCH_MODE = "data_fetch_mode"

        const val KEY_TS_HOLIDAYS = "sync_ts_holidays"
        const val KEY_TS_BASIC_CLASS = "sync_ts_basic_class"
        const val KEY_TS_SECOND_TERM_CLASS = "sync_ts_second_term_class"
        const val KEY_TS_SUBJECT_MAPPINGS = "sync_ts_subject_mappings"

        const val KEY_TS_COMMON_SCHEDULE = "sync_ts_common_schedule"
        const val KEY_TS_ELECTIVES = "sync_ts_electives"
        const val KEY_TS_UPDATES = "sync_ts_updates"
        const val KEY_TS_EVENTS = "sync_ts_events"
        const val KEY_TS_ADDITIONAL_EVENTS = "sync_ts_additional_events"
        const val KEY_TS_TIMETABLE_CHANGES = "sync_ts_timetable_changes"
        const val KEY_TS_COURSE_CHANGES = "sync_ts_course_changes"
        const val KEY_TS_EXAM_SCHEDULE = "sync_ts_exam_schedule"
        const val KEY_TS_SPECIAL_SCHEDULE = "sync_ts_special_schedule"
        const val KEY_TS_WINTER_CLASS_SCHEDULE = "sync_ts_winter_class_schedule"

        val SATURDAY_LECTURE_ORIGINS = listOf("土曜講習①", "土曜講習②", "土曜講習③", "土曜講習④")
    }

    @androidx.annotation.VisibleForTesting
    var wifiStateOverrideForTesting: Boolean? = null

    // Config & Status Flows
    private val _urlsConfig = MutableStateFlow(loadUrlsConfig())
    val urlsConfig: StateFlow<CsvUrlsConfig> = _urlsConfig.asStateFlow()

    private val _dataFetchMode = MutableStateFlow(loadDataFetchMode())
    val dataFetchMode: StateFlow<DataFetchMode> = _dataFetchMode.asStateFlow()

    private val _syncStatus = MutableStateFlow(loadSyncStatus())
    val syncStatus: StateFlow<CsvSyncStatus> = _syncStatus.asStateFlow()

    // Parsed In-Memory Caches
    var basicClassSchedule: List<BasicClassScheduleRow> = emptyList()
        private set
    var commonSchedules: List<CommonScheduleRow> = emptyList()
        private set
    var electives: List<ElectiveItemRow> = emptyList()
        private set
    var events: List<EventRow> = emptyList()
        private set
    var additionalEvents: List<AdditionalEventRow> = emptyList()
        private set
    var holidays: List<HolidayRow> = emptyList()
        private set
    var updateHistories: List<UpdateHistoryRow> = emptyList()
        private set
    var latestAppUpdateInfo: AppUpdateInfo? = null
        private set
    var timetableChanges: List<TimetableChangeNotificationRow> = emptyList()
        private set
    var courseChanges: List<CourseChangeNotificationRow> = emptyList()
        private set
    var examSchedules: List<ExamScheduleRow> = emptyList()
        private set
    var subjectMappings: List<SubjectMappingRow> = emptyList()
        private set
    var specialSchedules: List<SpecialScheduleRow> = emptyList()
        private set
    var secondTermClassSchedule: List<BasicClassScheduleRow> = emptyList()
        private set
    var winterClassSchedule: List<WinterClassScheduleRow> = emptyList()
        private set
    private var sourceToTargetMap: Map<String, String> = emptyMap()
    private var targetToSourcesMap: Map<String, Set<String>> = emptyMap()

    // Pre-indexed fast-lookup maps for ultra-responsive navigation (O(1) access)
    private var examSchedulesByDate: Map<Pair<Int, Int>, List<ExamScheduleRow>> = emptyMap()
    private var specialSchedulesByDate: Map<Pair<Int, Int>, List<SpecialScheduleRow>> = emptyMap()
    private var commonSchedulesByDate: Map<Pair<Int, Int>, CommonScheduleRow> = emptyMap()
    private var timetableChangesByDate: Map<Pair<Int, Int>, List<TimetableChangeNotificationRow>> = emptyMap()
    private var courseChangesByDate: Map<Pair<Int, Int>, List<CourseChangeNotificationRow>> = emptyMap()
    private var eventsByDate: Map<Pair<Int, Int>, List<EventRow>> = emptyMap()
    private var additionalEventsByDate: Map<Pair<Int, Int>, List<AdditionalEventRow>> = emptyMap()
    private var holidaysByDate: Map<Pair<Int, Int>, HolidayRow> = emptyMap()
    private var winterSchedulesByDate: Map<Pair<Int, Int>, List<WinterClassScheduleRow>> = emptyMap()
    private var distinctElectiveOrigins: List<String> = emptyList()



    private fun rebuildIndexMaps() {
        examSchedulesByDate = examSchedules.groupBy { it.month to it.day }
        specialSchedulesByDate = specialSchedules.groupBy { it.month to it.day }
        commonSchedulesByDate = commonSchedules.associateBy { it.month to it.day }
        timetableChangesByDate = timetableChanges.groupBy { it.month to it.day }
        courseChangesByDate = courseChanges.groupBy { it.month to it.day }
        eventsByDate = events.groupBy { it.month to it.day }
        additionalEventsByDate = additionalEvents.groupBy { it.month to it.day }
        holidaysByDate = holidays.associateBy { it.month to it.day }
        winterSchedulesByDate = winterClassSchedule.groupBy { it.month to it.day }
        val baseOrigins = electives.map { it.origin.trim() }.filter { it.isNotBlank() }
        distinctElectiveOrigins = (baseOrigins + SATURDAY_LECTURE_ORIGINS + "土曜講習").distinct()
    }

    init {
        loadAndParseLocalData()
    }

    private fun loadUrlsConfig(): CsvUrlsConfig {
        val defaultConfig = CsvUrlsConfig()
        // 過去の別URLがSharedPreferencesに残っていた場合に備え、ユーザー指定の正しいURLを確実に反映
        val savedCommon = prefs.getString("url_common_schedule", null)
        val savedBasic = prefs.getString("url_basic_class", null)
        val savedElectives = prefs.getString("url_electives", null)
        val savedUpdates = prefs.getString("url_updates", null)
        val savedEvents = prefs.getString("url_events", null)
        val savedHolidays = prefs.getString("url_holidays", null)
        val savedTimetableChangeSheet = prefs.getString("url_timetable_change_sheet", null)
        val savedCourseChangeSheet = prefs.getString("url_course_change_sheet", null)
        val savedExamSchedule = prefs.getString("url_exam_schedule", null)
        val savedSubjectMapping = prefs.getString("url_subject_mapping", null)

        val isLegacyUrl = savedCommon != null && (savedCommon.contains("pubhtml") || !savedCommon.contains("gid=598100052"))

        if (isLegacyUrl) {
            // 旧URLをクリアして新しいデフォルトURLを保存
            saveUrlsConfig(defaultConfig)
            return defaultConfig
        }

        // 更新情報URLが旧デフォルト（gid=2144261983）または未設定の場合は、新デフォルトにマイグレーションしキャッシュもクリア
        val isLegacyUpdates = savedUpdates != null && savedUpdates.contains("gid=2144261983")
        val effectiveUpdates = if (isLegacyUpdates || savedUpdates.isNullOrBlank()) {
            prefs.edit()
                .putString("url_updates", defaultConfig.updatesUrl)
                .remove("csv_cache_updates")
                .apply()
            defaultConfig.updatesUrl
        } else {
            savedUpdates
        }

        val effectiveExamSchedule = if (savedExamSchedule.isNullOrBlank()) {
            prefs.edit()
                .putString("url_exam_schedule", defaultConfig.examScheduleUrl)
                .apply()
            defaultConfig.examScheduleUrl
        } else {
            savedExamSchedule
        }

        val effectiveSubjectMapping = if (savedSubjectMapping.isNullOrBlank()) {
            prefs.edit()
                .putString("url_subject_mapping", defaultConfig.subjectMappingUrl)
                .apply()
            defaultConfig.subjectMappingUrl
        } else {
            savedSubjectMapping
        }

        val savedSpecial = prefs.getString("url_special_schedule", null)
        val effectiveSpecial = if (savedSpecial.isNullOrBlank()) {
            defaultConfig.specialScheduleUrl
        } else {
            savedSpecial
        }

        val savedSecondTerm = prefs.getString("url_second_term_class", null)
        val effectiveSecondTerm = if (savedSecondTerm.isNullOrBlank()) {
            defaultConfig.secondTermClassUrl
        } else {
            savedSecondTerm
        }

        val savedWinterClass = prefs.getString("url_winter_class_schedule", null)
        val effectiveWinterClass = if (savedWinterClass.isNullOrBlank()) {
            prefs.edit()
                .putString("url_winter_class_schedule", defaultConfig.winterClassScheduleUrl)
                .apply()
            defaultConfig.winterClassScheduleUrl
        } else {
            CsvUrlsConfig.normalizeCsvUrl(savedWinterClass)
        }

        val savedAdditionalEvents = prefs.getString("url_additional_events", null)
        val effectiveAdditionalEvents = if (savedAdditionalEvents.isNullOrBlank()) {
            prefs.edit()
                .putString("url_additional_events", defaultConfig.additionalEventsUrl)
                .apply()
            defaultConfig.additionalEventsUrl
        } else {
            CsvUrlsConfig.normalizeCsvUrl(savedAdditionalEvents)
        }

        val isLegacyTimetableChange = savedTimetableChangeSheet != null &&
            (savedTimetableChangeSheet.contains("2PACX-1vQiStJ") || savedTimetableChangeSheet.contains("gid=1149682638"))
        val effectiveTimetableChange = if (isLegacyTimetableChange || savedTimetableChangeSheet.isNullOrBlank()) {
            prefs.edit()
                .putString("url_timetable_change_sheet", defaultConfig.timetableChangeSheetUrl)
                .remove("csv_cache_timetable_changes")
                .apply()
            defaultConfig.timetableChangeSheetUrl
        } else {
            savedTimetableChangeSheet
        }

        val isLegacyCourseChange = savedCourseChangeSheet != null &&
            (savedCourseChangeSheet.contains("2PACX-1vQiStJ") || savedCourseChangeSheet.contains("gid=1592703701"))
        val effectiveCourseChange = if (isLegacyCourseChange || savedCourseChangeSheet.isNullOrBlank()) {
            prefs.edit()
                .putString("url_course_change_sheet", defaultConfig.courseChangeSheetUrl)
                .remove("csv_cache_course_changes")
                .apply()
            defaultConfig.courseChangeSheetUrl
        } else {
            savedCourseChangeSheet
        }

        return CsvUrlsConfig(
            commonScheduleUrl = savedCommon ?: defaultConfig.commonScheduleUrl,
            basicClassUrl = savedBasic ?: defaultConfig.basicClassUrl,
            electivesUrl = savedElectives ?: defaultConfig.electivesUrl,
            updatesUrl = effectiveUpdates,
            eventsUrl = savedEvents ?: defaultConfig.eventsUrl,
            additionalEventsUrl = effectiveAdditionalEvents,
            holidaysUrl = savedHolidays ?: defaultConfig.holidaysUrl,
            timetableChangeSheetUrl = effectiveTimetableChange,
            courseChangeSheetUrl = effectiveCourseChange,
            examScheduleUrl = effectiveExamSchedule,
            subjectMappingUrl = effectiveSubjectMapping,
            specialScheduleUrl = effectiveSpecial,
            secondTermClassUrl = effectiveSecondTerm,
            winterClassScheduleUrl = effectiveWinterClass,
            reportUrl = prefs.getString("url_report", defaultConfig.reportUrl) ?: defaultConfig.reportUrl,
            timetableChangeUrl = prefs.getString("url_timetable_change", defaultConfig.timetableChangeUrl) ?: defaultConfig.timetableChangeUrl
        )
    }

    fun saveUrlsConfig(config: CsvUrlsConfig) {
        val oldUpdatesUrl = prefs.getString("url_updates", null)
        val normalizedAdditionalEventsUrl = CsvUrlsConfig.normalizeCsvUrl(config.additionalEventsUrl)
        val normalizedWinterUrl = CsvUrlsConfig.normalizeCsvUrl(config.winterClassScheduleUrl)
        val updatedConfig = config.copy(
            additionalEventsUrl = normalizedAdditionalEventsUrl,
            winterClassScheduleUrl = normalizedWinterUrl
        )
        val edit = prefs.edit()
            .putString("url_common_schedule", updatedConfig.commonScheduleUrl.trim())
            .putString("url_basic_class", updatedConfig.basicClassUrl.trim())
            .putString("url_electives", updatedConfig.electivesUrl.trim())
            .putString("url_updates", updatedConfig.updatesUrl.trim())
            .putString("url_events", updatedConfig.eventsUrl.trim())
            .putString("url_additional_events", normalizedAdditionalEventsUrl)
            .putString("url_holidays", updatedConfig.holidaysUrl.trim())
            .putString("url_timetable_change_sheet", updatedConfig.timetableChangeSheetUrl.trim())
            .putString("url_course_change_sheet", updatedConfig.courseChangeSheetUrl.trim())
            .putString("url_exam_schedule", updatedConfig.examScheduleUrl.trim())
            .putString("url_subject_mapping", updatedConfig.subjectMappingUrl.trim())
            .putString("url_special_schedule", updatedConfig.specialScheduleUrl.trim())
            .putString("url_second_term_class", updatedConfig.secondTermClassUrl.trim())
            .putString("url_winter_class_schedule", normalizedWinterUrl)
            .putString("url_report", updatedConfig.reportUrl.trim())
            .putString("url_timetable_change", updatedConfig.timetableChangeUrl.trim())

        if (oldUpdatesUrl != null && oldUpdatesUrl != updatedConfig.updatesUrl.trim()) {
            // URLが変更された場合は更新キャッシュを削除して古い情報が残らないようにする
            edit.remove("csv_cache_updates")
        }
        edit.apply()
        _urlsConfig.value = updatedConfig
    }

    private fun loadDataFetchMode(): DataFetchMode {
        val raw = prefs.getString(KEY_DATA_FETCH_MODE, DataFetchMode.INCLUDE_MOBILE.name)
        return try {
            if (raw != null) DataFetchMode.valueOf(raw) else DataFetchMode.INCLUDE_MOBILE
        } catch (_: Exception) {
            DataFetchMode.INCLUDE_MOBILE
        }
    }

    fun setDataFetchMode(mode: DataFetchMode) {
        prefs.edit().putString(KEY_DATA_FETCH_MODE, mode.name).apply()
        _dataFetchMode.value = mode
    }

    fun isWifiConnected(): Boolean {
        wifiStateOverrideForTesting?.let { return it }
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Throwable) {
            false
        }
    }

    fun shouldFetchOnCurrentNetwork(
        isWifiOnlyCsv: Boolean,
        wifiConnected: Boolean = isWifiConnected(),
        mode: DataFetchMode = _dataFetchMode.value
    ): Boolean {
        return when (mode) {
            DataFetchMode.WIFI_ONLY -> wifiConnected
            DataFetchMode.INCLUDE_MOBILE -> if (isWifiOnlyCsv) wifiConnected else true
        }
    }

    private fun loadSyncStatus(): CsvSyncStatus {
        return CsvSyncStatus(
            isSyncing = false,
            lastSyncTime = prefs.getString("last_sync_time", null),
            lastSyncSuccess = prefs.getBoolean("last_sync_success", true),
            lastSyncMessage = prefs.getString("last_sync_message", "外部CSV同期待機中") ?: "外部CSV同期待機中"
        )
    }

    fun loadAndParseLocalData() {
        val basicCsv = prefs.getString("csv_cache_basic_class", null) ?: DefaultCsvData.BASIC_CLASS_CSV
        val commonCsv = prefs.getString("csv_cache_common_schedule", null) ?: DefaultCsvData.COMMON_SCHEDULE_CSV
        val electivesCsv = prefs.getString("csv_cache_electives", null) ?: DefaultCsvData.ELECTIVES_CSV
        val eventsCsv = prefs.getString("csv_cache_events", null) ?: DefaultCsvData.EVENTS_CSV
        val additionalEventsCsv = prefs.getString("csv_cache_additional_events", null) ?: DefaultCsvData.ADDITIONAL_EVENTS_CSV
        val holidaysCsv = prefs.getString("csv_cache_holidays", null) ?: DefaultCsvData.HOLIDAYS_CSV
        val updatesCsv = prefs.getString("csv_cache_updates", null) ?: DefaultCsvData.UPDATE_HISTORY_CSV
        val timetableChangesCsv = prefs.getString("csv_cache_timetable_changes", null) ?: DefaultCsvData.TIMETABLE_CHANGE_CSV
        val courseChangesCsv = prefs.getString("csv_cache_course_changes", null) ?: DefaultCsvData.COURSE_CHANGE_CSV
        val examScheduleCsv = prefs.getString("csv_cache_exam_schedule", null) ?: DefaultCsvData.EXAM_SCHEDULE_CSV
        val subjectMappingCsv = prefs.getString("csv_cache_subject_mappings", null) ?: DefaultCsvData.SUBJECT_MAPPING_CSV
        val specialScheduleCsv = prefs.getString("csv_cache_special_schedule", null) ?: DefaultCsvData.SPECIAL_SCHEDULE_CSV
        val secondTermCsv = prefs.getString("csv_cache_second_term_class", null) ?: DefaultCsvData.SECOND_TERM_CLASS_CSV
        val winterClassCsv = prefs.getString("csv_cache_winter_class_schedule", null) ?: DefaultCsvData.WINTER_CLASS_SCHEDULE_CSV

        basicClassSchedule = CsvParser.parseBasicClassSchedule(basicCsv)
        secondTermClassSchedule = if (secondTermCsv.isNotBlank()) CsvParser.parseBasicClassSchedule(secondTermCsv) else emptyList()
        winterClassSchedule = if (winterClassCsv.isNotBlank()) CsvParser.parseWinterClassSchedule(winterClassCsv) else emptyList()
        commonSchedules = CsvParser.parseCommonSchedule(commonCsv)
        electives = CsvParser.parseElectives(electivesCsv)
        events = CsvParser.parseEvents(eventsCsv)
        additionalEvents = if (additionalEventsCsv.isNotBlank()) CsvParser.parseAdditionalEvents(additionalEventsCsv) else emptyList()
        holidays = CsvParser.parseHolidays(holidaysCsv)
        updateHistories = CsvParser.parseUpdateHistory(updatesCsv)
        latestAppUpdateInfo = CsvParser.parseAppUpdateInfo(updatesCsv)
        timetableChanges = CsvParser.parseTimetableChanges(timetableChangesCsv)
        courseChanges = CsvParser.parseCourseChanges(courseChangesCsv)
        examSchedules = CsvParser.parseExamSchedule(examScheduleCsv)
        updateSubjectMappings(CsvParser.parseSubjectMapping(subjectMappingCsv))
        specialSchedules = if (specialScheduleCsv.isNotBlank()) CsvParser.parseSpecialSchedule(specialScheduleCsv) else emptyList()
        rebuildIndexMaps()

        _syncStatus.value = _syncStatus.value.copy(
            basicCount = basicClassSchedule.size,
            secondTermCount = secondTermClassSchedule.size,
            commonCount = commonSchedules.size,
            electiveCount = electives.size,
            eventCount = events.size,
            additionalEventCount = additionalEvents.size,
            holidayCount = holidays.size,
            updateCount = updateHistories.size,
            timetableChangeCount = timetableChanges.size,
            courseChangeCount = courseChanges.size,
            examCount = examSchedules.size,
            subjectMappingCount = subjectMappings.size,
            specialScheduleCount = specialSchedules.size,
            winterClassScheduleCount = winterClassSchedule.size
        )
    }

    fun updateSubjectMappings(list: List<SubjectMappingRow>) {
        subjectMappings = list
        val sToT = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        val tToS = java.util.TreeMap<String, MutableSet<String>>(String.CASE_INSENSITIVE_ORDER)
        // デフォルトで「現世読」->「現代世界を読む」のマッピングを登録
        sToT["現世読"] = "現代世界を読む"
        tToS.getOrPut("現代世界を読む") { mutableSetOf() }.add("現世読")
        for (item in list) {
            val src = item.source.trim()
            val tgt = item.target.trim()
            if (src.isNotEmpty() && tgt.isNotEmpty()) {
                sToT[src] = tgt
                tToS.getOrPut(tgt) { mutableSetOf() }.add(src)
            }
        }
        sourceToTargetMap = sToT
        targetToSourcesMap = tToS
    }

    fun setSubjectMappingsForTesting(list: List<SubjectMappingRow>) {
        updateSubjectMappings(list)
    }

    fun shouldFetchCsv(cacheKey: String, timestampKey: String, intervalMillis: Long, force: Boolean): Boolean {
        if (force) return true
        if (!prefs.contains(cacheKey)) return true
        val lastSync = prefs.getLong(timestampKey, 0L)
        if (lastSync <= 0L) return true
        val elapsed = System.currentTimeMillis() - lastSync
        return elapsed >= intervalMillis
    }

    fun clearAllCache() {
        prefs.edit()
            .remove("csv_cache_basic_class")
            .remove("csv_cache_common_schedule")
            .remove("csv_cache_electives")
            .remove("csv_cache_events")
            .remove("csv_cache_additional_events")
            .remove("csv_cache_holidays")
            .remove("csv_cache_updates")
            .remove("csv_cache_timetable_changes")
            .remove("csv_cache_course_changes")
            .remove("csv_cache_exam_schedule")
            .remove("csv_cache_subject_mappings")
            .remove("csv_cache_special_schedule")
            .remove("csv_cache_second_term_class")
            .remove("csv_cache_winter_class_schedule")
            .remove(KEY_TS_HOLIDAYS)
            .remove(KEY_TS_BASIC_CLASS)
            .remove(KEY_TS_SECOND_TERM_CLASS)
            .remove(KEY_TS_SUBJECT_MAPPINGS)
            .remove(KEY_TS_COMMON_SCHEDULE)
            .remove(KEY_TS_ELECTIVES)
            .remove(KEY_TS_UPDATES)
            .remove(KEY_TS_EVENTS)
            .remove(KEY_TS_ADDITIONAL_EVENTS)
            .remove(KEY_TS_TIMETABLE_CHANGES)
            .remove(KEY_TS_COURSE_CHANGES)
            .remove(KEY_TS_EXAM_SCHEDULE)
            .remove(KEY_TS_SPECIAL_SCHEDULE)
            .remove(KEY_TS_WINTER_CLASS_SCHEDULE)
            .remove("last_sync_time")
            .remove("last_sync_message")
            .apply()
        loadAndParseLocalData()
    }

    /**
     * Downloads CSVs every 60 minutes (or immediately when force = true).
     * Wi-Fi-only CSVs (basicClass, secondTermClass, electives, holidays, subjectMapping) are only
     * fetched over Wi-Fi. When DataFetchMode is WIFI_ONLY, all CSVs require Wi-Fi.
     */
    suspend fun syncAllCsvs(force: Boolean = true): Result<String> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            _syncStatus.value = _syncStatus.value.copy(isSyncing = true, lastSyncMessage = "CSVデータをダウンロード中...")

            val config = _urlsConfig.value
            val errors = mutableListOf<String>()
            var updatedCount = 0
            val now = System.currentTimeMillis()
            val wifiConnected = isWifiConnected()
            val fetchMode = _dataFetchMode.value

            val canFetchWifiOnlyGroup = shouldFetchOnCurrentNetwork(
                isWifiOnlyCsv = true,
                wifiConnected = wifiConnected,
                mode = fetchMode
            )
            val canFetchMobileAllowedGroup = shouldFetchOnCurrentNetwork(
                isWifiOnlyCsv = false,
                wifiConnected = wifiConnected,
                mode = fetchMode
            )

            // すべてのCSVを60分間隔で取得判定。ただし低頻度グループはWi-Fi環境でのみ取得
            val fetchHolidays = canFetchWifiOnlyGroup && shouldFetchCsv("csv_cache_holidays", KEY_TS_HOLIDAYS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchBasic = canFetchWifiOnlyGroup && shouldFetchCsv("csv_cache_basic_class", KEY_TS_BASIC_CLASS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchSecondTerm = canFetchWifiOnlyGroup && shouldFetchCsv("csv_cache_second_term_class", KEY_TS_SECOND_TERM_CLASS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchSubjectMapping = canFetchWifiOnlyGroup && shouldFetchCsv("csv_cache_subject_mappings", KEY_TS_SUBJECT_MAPPINGS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchElectives = canFetchWifiOnlyGroup && shouldFetchCsv("csv_cache_electives", KEY_TS_ELECTIVES, INTERVAL_60_MINUTES_MILLIS, force)

            // 高頻度グループは設定が「モバイル通信含む」ならモバイル通信でも取得、「Wi-Fiのみ」ならWi-Fi環境でのみ取得
            val fetchCommon = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_common_schedule", KEY_TS_COMMON_SCHEDULE, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchUpdates = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_updates", KEY_TS_UPDATES, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchEvents = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_events", KEY_TS_EVENTS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchAdditionalEvents = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_additional_events", KEY_TS_ADDITIONAL_EVENTS, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchTimetableChanges = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_timetable_changes", KEY_TS_TIMETABLE_CHANGES, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchCourseChanges = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_course_changes", KEY_TS_COURSE_CHANGES, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchExam = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_exam_schedule", KEY_TS_EXAM_SCHEDULE, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchSpecial = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_special_schedule", KEY_TS_SPECIAL_SCHEDULE, INTERVAL_60_MINUTES_MILLIS, force)
            val fetchWinterClass = canFetchMobileAllowedGroup && shouldFetchCsv("csv_cache_winter_class_schedule", KEY_TS_WINTER_CLASS_SCHEDULE, INTERVAL_60_MINUTES_MILLIS, force)

            val skippedDueToWifi = !canFetchWifiOnlyGroup || !canFetchMobileAllowedGroup

        coroutineScope {
            val commonDeferred = if (fetchCommon && config.commonScheduleUrl.isNotBlank()) {
                async { fetchUrlContent(config.commonScheduleUrl) }
            } else null

            val basicDeferred = if (fetchBasic && config.basicClassUrl.isNotBlank()) {
                async { fetchUrlContent(config.basicClassUrl) }
            } else null

            val electivesDeferred = if (fetchElectives && config.electivesUrl.isNotBlank()) {
                async { fetchUrlContent(config.electivesUrl) }
            } else null

            val updatesDeferred = if (fetchUpdates && config.updatesUrl.isNotBlank()) {
                async { fetchUrlContent(config.updatesUrl) }
            } else null

            val eventsDeferred = if (fetchEvents && config.eventsUrl.isNotBlank()) {
                async { fetchUrlContent(config.eventsUrl) }
            } else null

            val additionalEventsUrlNormalized = CsvUrlsConfig.normalizeCsvUrl(config.additionalEventsUrl)
            val additionalEventsDeferred = if (fetchAdditionalEvents && additionalEventsUrlNormalized.isNotBlank()) {
                async { fetchUrlContent(additionalEventsUrlNormalized) }
            } else null

            val holidaysDeferred = if (fetchHolidays && config.holidaysUrl.isNotBlank()) {
                async { fetchUrlContent(config.holidaysUrl) }
            } else null

            val timetableChangesDeferred = if (fetchTimetableChanges && config.timetableChangeSheetUrl.isNotBlank()) {
                async { fetchUrlContent(config.timetableChangeSheetUrl) }
            } else null

            val courseChangesDeferred = if (fetchCourseChanges && config.courseChangeSheetUrl.isNotBlank()) {
                async { fetchUrlContent(config.courseChangeSheetUrl) }
            } else null

            val examDeferred = if (fetchExam && config.examScheduleUrl.isNotBlank()) {
                async { fetchUrlContent(config.examScheduleUrl) }
            } else null

            val subjectMappingDeferred = if (fetchSubjectMapping && config.subjectMappingUrl.isNotBlank()) {
                async { fetchUrlContent(config.subjectMappingUrl) }
            } else null

            val specialScheduleDeferred = if (fetchSpecial && config.specialScheduleUrl.isNotBlank()) {
                async { fetchUrlContent(config.specialScheduleUrl) }
            } else null

            val secondTermDeferred = if (fetchSecondTerm && config.secondTermClassUrl.isNotBlank()) {
                async { fetchUrlContent(config.secondTermClassUrl) }
            } else null

            val winterClassUrlNormalized = CsvUrlsConfig.normalizeCsvUrl(config.winterClassScheduleUrl)
            val winterClassDeferred = if (fetchWinterClass && winterClassUrlNormalized.isNotBlank()) {
                async { fetchUrlContent(winterClassUrlNormalized) }
            } else null

            commonDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_common_schedule", text)
                    .putLong(KEY_TS_COMMON_SCHEDULE, now)
                    .apply()
                commonSchedules = CsvParser.parseCommonSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("時間割予定: " + it.localizedMessage) }

            basicDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_basic_class", text)
                    .putLong(KEY_TS_BASIC_CLASS, now)
                    .apply()
                basicClassSchedule = CsvParser.parseBasicClassSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("前期クラス別時間割: " + it.localizedMessage) }

            electivesDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_electives", text)
                    .putLong(KEY_TS_ELECTIVES, now)
                    .apply()
                electives = CsvParser.parseElectives(text)
                updatedCount++
            }?.onFailure { errors.add("選択科目: " + it.localizedMessage) }

            updatesDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_updates", text)
                    .putLong(KEY_TS_UPDATES, now)
                    .apply()
                updateHistories = CsvParser.parseUpdateHistory(text)
                latestAppUpdateInfo = CsvParser.parseAppUpdateInfo(text)
                updatedCount++
            }?.onFailure { errors.add("更新情報: " + it.localizedMessage) }

            eventsDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_events", text)
                    .putLong(KEY_TS_EVENTS, now)
                    .apply()
                events = CsvParser.parseEvents(text)
                updatedCount++
            }?.onFailure { errors.add("行事予定: " + it.localizedMessage) }

            additionalEventsDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_additional_events", text)
                    .putLong(KEY_TS_ADDITIONAL_EVENTS, now)
                    .apply()
                additionalEvents = CsvParser.parseAdditionalEvents(text)
                updatedCount++
            }?.onFailure { errors.add("追加行事予定: " + it.localizedMessage) }

            holidaysDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_holidays", text)
                    .putLong(KEY_TS_HOLIDAYS, now)
                    .apply()
                holidays = CsvParser.parseHolidays(text)
                updatedCount++
            }?.onFailure { errors.add("祝日: " + it.localizedMessage) }

            timetableChangesDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_timetable_changes", text)
                    .putLong(KEY_TS_TIMETABLE_CHANGES, now)
                    .apply()
                timetableChanges = CsvParser.parseTimetableChanges(text)
                updatedCount++
            }?.onFailure { errors.add("時間割変更届: " + it.localizedMessage) }

            courseChangesDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_course_changes", text)
                    .putLong(KEY_TS_COURSE_CHANGES, now)
                    .apply()
                courseChanges = CsvParser.parseCourseChanges(text)
                updatedCount++
            }?.onFailure { errors.add("講座変更: " + it.localizedMessage) }

            examDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_exam_schedule", text)
                    .putLong(KEY_TS_EXAM_SCHEDULE, now)
                    .apply()
                examSchedules = CsvParser.parseExamSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("考査時間割: " + it.localizedMessage) }

            subjectMappingDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_subject_mappings", text)
                    .putLong(KEY_TS_SUBJECT_MAPPINGS, now)
                    .apply()
                val parsed = CsvParser.parseSubjectMapping(text)
                updateSubjectMappings(parsed)
                updatedCount++
            }?.onFailure { errors.add("科目対応表: " + it.localizedMessage) }

            specialScheduleDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_special_schedule", text)
                    .putLong(KEY_TS_SPECIAL_SCHEDULE, now)
                    .apply()
                specialSchedules = CsvParser.parseSpecialSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("特別時程時間割: " + it.localizedMessage) }

            secondTermDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_second_term_class", text)
                    .putLong(KEY_TS_SECOND_TERM_CLASS, now)
                    .apply()
                secondTermClassSchedule = CsvParser.parseBasicClassSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("後期クラス別時間割: " + it.localizedMessage) }

            winterClassDeferred?.await()?.onSuccess { text ->
                prefs.edit()
                    .putString("csv_cache_winter_class_schedule", text)
                    .putLong(KEY_TS_WINTER_CLASS_SCHEDULE, now)
                    .apply()
                winterClassSchedule = CsvParser.parseWinterClassSchedule(text)
                updatedCount++
            }?.onFailure { errors.add("12/11〜1/29クラス別時間割: " + it.localizedMessage) }
        }

        if (updatedCount > 0) {
            rebuildIndexMaps()
            onDataUpdated?.invoke()
        } else if (errors.isEmpty()) {
            loadAndParseLocalData()
            onDataUpdated?.invoke()
        }

        val nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("M/d HH:mm:ss", Locale.JAPANESE))
        val isSuccess = errors.isEmpty()
        val message = when {
            updatedCount > 0 && errors.isEmpty() && skippedDueToWifi -> "${updatedCount}種類のCSV同期に成功しました（Wi-Fi限定分は待機） - $nowStr"
            updatedCount > 0 && errors.isEmpty() -> "${updatedCount}種類のCSV同期に成功しました - $nowStr"
            updatedCount > 0 && errors.isNotEmpty() -> "${updatedCount}種類のCSV同期に成功しました 一部未更新 - $nowStr"
            errors.isEmpty() && fetchMode == DataFetchMode.WIFI_ONLY && !wifiConnected -> "Wi-Fi未接続のため同期をスキップしました（設定: Wi-Fiのみ） - $nowStr"
            errors.isEmpty() -> "最新のキャッシュデータを利用しています - $nowStr"
            else -> "インターネットに接続されていません キャッシュデータを表示しています"
        }

        prefs.edit()
            .putString("last_sync_time", nowStr)
            .putBoolean("last_sync_success", isSuccess)
            .putString("last_sync_message", message)
            .apply()

        _syncStatus.value = CsvSyncStatus(
            isSyncing = false,
            lastSyncTime = nowStr,
            lastSyncSuccess = isSuccess,
            lastSyncMessage = message,
            basicCount = basicClassSchedule.size,
            secondTermCount = secondTermClassSchedule.size,
            commonCount = commonSchedules.size,
            electiveCount = electives.size,
            eventCount = events.size,
            additionalEventCount = additionalEvents.size,
            holidayCount = holidays.size,
            updateCount = updateHistories.size,
            timetableChangeCount = timetableChanges.size,
            courseChangeCount = courseChanges.size,
            examCount = examSchedules.size,
            subjectMappingCount = subjectMappings.size,
            specialScheduleCount = specialSchedules.size,
            winterClassScheduleCount = winterClassSchedule.size
        )

        if (isSuccess) Result.success(message) else Result.failure(Exception(message))
        }
    }

    /**
     * Always fetches the latest update information CSV from the network (respecting WIFI_ONLY mode).
     */
    suspend fun syncUpdatesOnly(): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            if (!shouldFetchOnCurrentNetwork(isWifiOnlyCsv = false)) {
                return@withLock Result.failure(IllegalStateException("Wi-Fi未接続のため同期をスキップしました"))
            }
            val url = _urlsConfig.value.updatesUrl.trim()
            if (url.isBlank()) {
                return@withLock Result.failure(IllegalStateException("Updates URL is blank"))
            }
            val res = fetchUrlContent(url)
            res.onSuccess { text ->
                val now = System.currentTimeMillis()
                prefs.edit()
                    .putString("csv_cache_updates", text)
                    .putLong(KEY_TS_UPDATES, now)
                    .apply()
                updateHistories = CsvParser.parseUpdateHistory(text)
                latestAppUpdateInfo = CsvParser.parseAppUpdateInfo(text)
                _syncStatus.value = _syncStatus.value.copy(updateCount = updateHistories.size)
            }
            res.map { Unit }
        }
    }

    private fun fetchUrlContent(url: String): Result<String> {
        return try {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: ""
                    Result.success(body)
                } else {
                    Result.failure(Exception("HTTP ${response.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Helper to tokenize a string for natural order sorting, supporting numbers and circled numbers (①〜⑳).
     */
    private fun tokenizeForNaturalSort(s: String): List<Any> {
        val list = mutableListOf<Any>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c in '\u2460'..'\u2473') {
                val num = (c - '\u2460' + 1).toLong()
                list.add(num)
                i++
            } else if (c in '\u3251'..'\u325F') {
                val num = (c - '\u3251' + 21).toLong()
                list.add(num)
                i++
            } else if (c in '0'..'9' || c in '０'..'９') {
                var j = i
                var num = 0L
                while (j < s.length && (s[j] in '0'..'9' || s[j] in '０'..'９')) {
                    val digit = if (s[j] in '0'..'9') s[j] - '0' else s[j] - '０'
                    num = num * 10 + digit
                    j++
                }
                list.add(num)
                i = j
            } else {
                var j = i
                while (j < s.length && !(s[j] in '\u2460'..'\u2473') && !(s[j] in '\u3251'..'\u325F') && !(s[j] in '0'..'9' || s[j] in '０'..'９')) {
                    j++
                }
                list.add(s.substring(i, j))
                i = j
            }
        }
        return list
    }

    /**
     * 科目名の対応先（考査科目名・正式科目名）を取得。
     * マッピングに存在しない場合はそのままトリムした文字列を返す。
     */
    fun getTargetSubject(source: String): String {
        val s = CsvNormalizer.normalizeSubject(source)
        if (s.isEmpty()) return ""
        return sourceToTargetMap[s]
            ?: sourceToTargetMap.entries.find { it.key.equals(s, ignoreCase = true) }?.value
            ?: s
    }

    /**
     * 2つの科目名が合致するかどうかを判定。
     * CsvNormalizerによる英数字・記号・同義語の共通パイプライン正規化を行い、
     * 完全一致および科目名対応表（マッピング: source <-> target）を用いて照合します。
     * （※講座番号等の識別子は別科目として区別します）
     */
    fun isSubjectMatch(name1: String, name2: String): Boolean {
        if (name1 == name2) return true
        if (name1.equals(name2, ignoreCase = true)) return true

        val s1 = CsvNormalizer.normalizeSubject(name1)
        val s2 = CsvNormalizer.normalizeSubject(name2)
        if (s1.isEmpty() || s2.isEmpty()) return false
        if (s1.equals(s2, ignoreCase = true)) return true

        // Science L match (物L <-> 物理L, 化L <-> 化学L, etc.)
        val sci1 = ScienceLType.fromSubject(s1)
        val sci2 = ScienceLType.fromSubject(s2)
        if (sci1 != null && sci2 != null) {
            if (sci1 != sci2) return false
            val num1 = s1.filter { it in '\u2460'..'\u2473' || it in '0'..'9' }
            val num2 = s2.filter { it in '\u2460'..'\u2473' || it in '0'..'9' }
            if (num1.isNotEmpty() && num2.isNotEmpty() && num1 != num2) {
                return false
            }
            return true
        }

        // Saturday lecture match (土曜講習① <-> 土講① <-> 土曜講習1 <-> 土講1)
        val sat1 = normalizeSaturdayLectureName(s1)
        val sat2 = normalizeSaturdayLectureName(s2)
        if (sat1.isNotBlank() && sat2.isNotBlank()) {
            return sat1 == sat2
        }

        // 1) s1 が source で s2 が target
        val target1 = sourceToTargetMap[s1]
        if (target1 != null && target1.equals(s2, ignoreCase = true)) return true

        // 2) s2 が source で s1 が target
        val target2 = sourceToTargetMap[s2]
        if (target2 != null && target2.equals(s1, ignoreCase = true)) return true

        // 3) 両方が source であり同一の target を参照している場合 (例: ⅡLa① と ⅡLa②)
        if (target1 != null && target2 != null && target1.equals(target2, ignoreCase = true)) {
            // 講座番号等の識別子が異なる場合（例: 日特① と 日特②）は別科目
            val num1 = s1.filter { it in '\u2460'..'\u2473' || it in '0'..'9' }
            val num2 = s2.filter { it in '\u2460'..'\u2473' || it in '0'..'9' }
            if (num1.isNotEmpty() && num2.isNotEmpty() && num1 != num2) {
                return false
            }
            return true
        }

        // 4) target から source 群への逆引き照合
        val sources1 = targetToSourcesMap[s1]
        if (sources1 != null && sources1.any { it.equals(s2, ignoreCase = true) }) return true

        val sources2 = targetToSourcesMap[s2]
        if (sources2 != null && sources2.any { it.equals(s1, ignoreCase = true) }) return true

        return false
    }

    fun normalizeSaturdayLectureName(name: String): String {
        val s = name.trim()
        if (!s.startsWith("土曜講習") && !s.startsWith("土講")) return ""
        val num = s.find { it in '\u2460'..'\u2464' || it in '1'..'4' } ?: return ""
        val circled = when (num) {
            '①', '1' -> "①"
            '②', '2' -> "②"
            '③', '3' -> "③"
            '④', '4' -> "④"
            else -> ""
        }
        return if (circled.isNotBlank()) "土曜講習$circled" else ""
    }

    fun toCircledNumber(n: Int): String {
        return when (n) {
            1 -> "①"
            2 -> "②"
            3 -> "③"
            4 -> "④"
            5 -> "⑤"
            6 -> "⑥"
            7 -> "⑦"
            8 -> "⑧"
            9 -> "⑨"
            10 -> "⑩"
            else -> "$n"
        }
    }

    private fun extractSaturdayLectureSubjects(text: String): Set<String> {
        val norm = CsvNormalizer.normalizeSubject(text)
        if (norm.isBlank()) return emptySet()
        val found = linkedSetOf<String>()
        if (norm.contains("数学D") || norm.contains("数D")) found.add("数学D")
        if (norm.contains("数学F") || norm.contains("数F") ||
            Regex("""(数学|数)D[/・,、\s]+F""").containsMatchIn(norm)) {
            found.add("数学F")
        }
        if (norm.contains("倫理")) found.add("倫理")
        if (norm.contains("数学E") || norm.contains("数E") ||
            Regex("""倫理[/・,、\s]+E""").containsMatchIn(norm)) {
            found.add("数学E")
        }
        if (norm.contains("国語A") || norm.contains("国A")) found.add("国語A")
        if (norm.contains("国語B") || norm.contains("国B")) found.add("国語B")
        return found
    }

    private fun satOriginForSubject(subject: String): String? = when (subject) {
        "数学D", "数学F" -> "土曜講習①"
        "倫理", "数学E" -> "土曜講習②"
        "国語A" -> "土曜講習③"
        "国語B" -> "土曜講習④"
        else -> null
    }

    private fun allOptionsForSatOrigin(satOrigin: String): Set<String> = when (satOrigin) {
        "土曜講習①" -> linkedSetOf("数学D", "数学F")
        "土曜講習②" -> linkedSetOf("倫理", "数学E")
        "土曜講習③" -> linkedSetOf("国語A")
        "土曜講習④" -> linkedSetOf("国語B")
        else -> emptySet()
    }

    fun isSaturdayLectureSubject(subject: String, period: Int): Boolean {
        val s = subject.trim()
        if (s.isBlank()) return false
        val circled = toCircledNumber(period)
        if (s == "土曜講習$circled" || s == "土曜講習$period" || s == "土講$circled" || s == "土講$period" ||
            s == "土曜講習" || s == "土講" || s.startsWith("土曜講習") || s.startsWith("土講")) {
            return true
        }
        return extractSaturdayLectureSubjects(s).isNotEmpty()
    }

    private fun compareNaturalOrder(a: String, b: String): Int {
        val tokensA = tokenizeForNaturalSort(a)
        val tokensB = tokenizeForNaturalSort(b)
        val len = minOf(tokensA.size, tokensB.size)
        for (i in 0 until len) {
            val tA = tokensA[i]
            val tB = tokensB[i]
            if (tA is Long && tB is Long) {
                val cmp = tA.compareTo(tB)
                if (cmp != 0) return cmp
            } else {
                val cmp = tA.toString().compareTo(tB.toString(), ignoreCase = true)
                if (cmp != 0) return cmp
            }
        }
        return tokensA.size.compareTo(tokensB.size)
    }

    /**
     * Retrieves elective options for a specific class (1-9組).
     * Returns a map of Origin Subject Name -> List of Elective Names.
     * Excludes elective subjects not taken by this class, and sorts origins and options in natural order.
     */
    fun getElectiveOptionsForClass(classId: String): Map<String, List<String>> {
        val resultMap = LinkedHashMap<String, MutableList<String>>()
        val rawId = classId.replace("組", "").trim()

        // 1. Discover origin subjects used in basicClassSchedule / winterClassSchedule for this class (both terms)
        val classBasicRows = (basicClassSchedule + secondTermClassSchedule).filter {
            val rowClass = it.classId.trim().replace("組", "")
            rowClass == rawId || rowClass == classId
        }
        val classWinterRows = winterClassSchedule.filter {
            val rowClass = it.classId.trim().replace("組", "")
            rowClass == rawId || rowClass == classId
        }

        val periodsInClass = (classBasicRows.flatMap { it.periods } + classWinterRows.flatMap { it.periods })
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()

        // 2. Collect all distinct origins from electives CSV
        val allCsvOrigins = electives.map { it.origin.trim() }.distinct().filter { it.isNotBlank() }

        // Filter: Only include origins that appear in this class's schedule (exclude others)
        // If periodsInClass is not empty, strictly include only origins taken by this class.
        val activeOrigins = if (periodsInClass.isNotEmpty()) {
            allCsvOrigins.filter { origin ->
                periodsInClass.any { p ->
                    p.equals(origin, ignoreCase = true) ||
                    origin.equals(p, ignoreCase = true) ||
                    p.contains(origin, ignoreCase = true) ||
                    origin.contains(p, ignoreCase = true) ||
                    p.split('/', ' ', '・', '_').any { part -> part.isNotBlank() && origin.contains(part, ignoreCase = true) } ||
                    origin.split('/', ' ', '・', '_').any { part -> part.isNotBlank() && p.contains(part, ignoreCase = true) }
                }
            }
        } else {
            allCsvOrigins
        }.sortedWith(Comparator { a, b -> compareNaturalOrder(a, b) })

        // 3. For each active origin, populate all corresponding electives from CSV and sort them
        for (originKey in activeOrigins) {
            val options = electives
                .filter { it.origin.trim().equals(originKey, ignoreCase = true) }
                .map { it.elective.trim() }
                .distinct()
                .filter { it.isNotBlank() }
                .sortedWith(Comparator { a, b -> compareNaturalOrder(a, b) })

            if (options.isNotEmpty()) {
                resultMap[originKey] = options.toMutableList()
            }
        }

        // 4. 土曜講習①〜④の欄を追加（それぞれ指定された選択肢 + 「なし」）
        resultMap["土曜講習①"] = mutableListOf("数学D", "数学F", "なし")
        resultMap["土曜講習②"] = mutableListOf("倫理", "数学E", "なし")
        resultMap["土曜講習③"] = mutableListOf("国語A", "なし")
        resultMap["土曜講習④"] = mutableListOf("国語B", "なし")

        return resultMap
    }

    /**
     * 考査時間割の教室名を解決。
     * - "$hr" の場合はHR教室（{クラス}+組、例: "3組"）と表示
     * - 教室指定があればそのまま表示（空白、"-" 以外）
     * - 考査CSVで空白等の場合は選択科目CSV等から教室を検索
     */
    fun resolveExamClassroom(rawRoom: String, classGroup: ClassGroup, subject: String = ""): String {
        val trimmed = rawRoom.trim()
        val classNum = classGroup.id.replace("組", "").trim().ifBlank {
            classGroup.name.replace("組", "").trim()
        }
        val hrClassroom = if (classNum.isNotBlank()) "${classNum}組" else classGroup.name.ifBlank { "HR教室" }
        val hrKeyword = "\$hr"

        if (trimmed.equals(hrKeyword, ignoreCase = true)) {
            return hrClassroom
        }
        if (trimmed.contains(hrKeyword, ignoreCase = true)) {
            return trimmed.replace(hrKeyword, hrClassroom, ignoreCase = true)
        }
        if (trimmed.isNotBlank() && trimmed != "-") {
            return trimmed
        }

        // 考査CSVの教室が空の場合、選択科目CSVから教室を探す
        val s = subject.trim()
        val electiveMatch = electives.find { it.elective.trim().equals(s, ignoreCase = true) }
            ?: electives.find { isSubjectMatch(it.elective, s) }
        if (electiveMatch != null && electiveMatch.name.isNotBlank()) {
            return electiveMatch.name.trim()
        }

        return resolveClassroom(subject, "", classGroup)
    }

    /**
     * Formats classroom name according to specification:
     * If name is in the form of "n組" (e.g. "1組", "2組", "A組"), appends "教室" -> ("1組教室").
     * Otherwise, displays as-is (e.g. "大講義室", "PC教室", "生物室").
     */
    fun formatClassroomName(rawName: String): String {
        val trimmed = rawName.trim()
        if (trimmed.isBlank()) return ""
        val isNGumi = (trimmed.matches(Regex("""^[0-9０-９A-Za-z]+組$""")) || trimmed.endsWith("組")) && !trimmed.endsWith("教室")
        return if (isNGumi) {
            "${trimmed}教室"
        } else {
            trimmed
        }
    }

    /**
     * Resolves schedule for a class, date, and period from the parsed CSVs,
     * decoding A/B/C period codes, applying user elective choices,
     * properly processing 講座変更 and 時間割変更届 (including electives within changes),
     * and resolving moving classrooms.
     */
    fun resolvePeriodSchedule(
        classGroup: ClassGroup,
        date: LocalDate,
        period: Int,
        userElectives: Map<String, String> = emptyMap()
    ): PeriodSchedule {
        val month = date.monthValue
        val day = date.dayOfMonth
        val rawClassId = classGroup.id.replace("組", "").trim()

        // 0. Check 考査時間割 (Exam Schedule) - クラスに関係なく適用（全クラス対象）
        val matchingExams = examSchedulesByDate[month to day]?.filter { exam ->
            exam.period == period &&
            (exam.classId.isBlank() || exam.classId.trim() == "0" || exam.classId.trim() == "全" ||
             exam.classId.trim() == classGroup.id.trim() ||
             exam.classId.replace("組", "").trim() == rawClassId ||
             exam.classId.trim() == classGroup.section.trim())
        } ?: emptyList()

        if (matchingExams.isNotEmpty()) {
            val userElectiveValues = userElectives.values.filter { it.isNotBlank() }

            // 0.1 Check Science L special case:
            // 考査時間割で、物理L, 化学L, 生物L, 地学Lの4つ（化学L①なども含む）は、複数とっている人がいるので、
            // 複数とっている場合は、物L/化Lのように表示する。
            val userScienceTypes = (userElectives.values + userElectives.keys)
                .filter { it.isNotBlank() }
                .flatMap { it.split('/') }
                .mapNotNull { ScienceLType.fromSubject(it) }
                .distinct()
                .sortedBy { it.sortOrder }

            val periodExamScienceTypes = matchingExams.flatMap { exam ->
                exam.subject.split('/').mapNotNull { ScienceLType.fromSubject(it) }
            }.distinct()

            val isPeriodAllScienceL = matchingExams.any { exam ->
                val s = exam.subject.trim()
                s.equals("理科演習L", ignoreCase = true) || s.contains("理科演習L") || s.startsWith("理科演習")
            }

            if (userScienceTypes.size >= 2 && (isPeriodAllScienceL || periodExamScienceTypes.isNotEmpty())) {
                val testedScienceTypes = userScienceTypes.filter { type ->
                    isPeriodAllScienceL ||
                    periodExamScienceTypes.contains(type) ||
                    matchingExams.any { exam ->
                        isSubjectMatch(type.label, exam.subject) ||
                        isSubjectMatch(type.shortName, exam.subject) ||
                        exam.subject.contains(type.label) ||
                        exam.subject.contains(type.shortName)
                    }
                }.sortedBy { it.sortOrder }

                if (testedScienceTypes.size >= 2) {
                    val combinedSubject = testedScienceTypes.joinToString("/") { it.shortName }
                    val matchedExams = matchingExams.filter { exam ->
                        val examType = ScienceLType.fromSubject(exam.subject)
                        if (examType != null) {
                            testedScienceTypes.contains(examType)
                        } else {
                            val splitTypes = exam.subject.split('/').mapNotNull { ScienceLType.fromSubject(it) }
                            if (splitTypes.isNotEmpty()) {
                                splitTypes.any { testedScienceTypes.contains(it) }
                            } else {
                                val s = exam.subject.trim()
                                s.equals("理科演習L", ignoreCase = true) || s.contains("理科演習L") ||
                                testedScienceTypes.any { type ->
                                    isSubjectMatch(type.label, exam.subject) ||
                                    isSubjectMatch(type.shortName, exam.subject)
                                }
                            }
                        }
                    }
                    val firstExam = matchedExams.firstOrNull() ?: matchingExams.first()
                    val resolvedRooms = matchedExams.map { exam ->
                        resolveExamClassroom(exam.classroom, classGroup, exam.subject)
                    }.filter { it.isNotBlank() && it != "-" }.distinct()

                    val combinedClassroom = if (resolvedRooms.isNotEmpty()) {
                        resolvedRooms.joinToString("/")
                    } else {
                        resolveExamClassroom(firstExam.classroom, classGroup, firstExam.subject)
                    }

                    return createPeriodSchedule(
                        period = period,
                        subject = combinedSubject,
                        classroom = combinedClassroom,
                        isChanged = false,
                        isExam = true,
                        startTime = firstExam.startTime,
                        endTime = firstExam.endTime,
                        isUnselectedElective = false
                    )
                }
            }

            // 1) ユーザーが選択した科目に合致する考査があるかチェック
            // 優先度A: 完全一致 (例: exam.subject == "日特①" かつ userChoice == "日特①")
            var userSelectedExam = matchingExams.find { exam ->
                userElectiveValues.any { userChoice ->
                    userChoice.equals(exam.subject.trim(), ignoreCase = true)
                }
            }

            // 優先度B: マッピング照合 (例: exam.subject == "日本史特講" かつ userChoice == "日特①")
            if (userSelectedExam == null) {
                userSelectedExam = matchingExams.find { exam ->
                    userElectiveValues.any { userChoice ->
                        isSubjectMatch(userChoice, exam.subject)
                    }
                }
            }

            if (userSelectedExam != null) {
                val classroom = resolveExamClassroom(userSelectedExam.classroom, classGroup, userSelectedExam.subject)
                return createPeriodSchedule(
                    period = period,
                    subject = userSelectedExam.subject,
                    classroom = classroom,
                    isChanged = false,
                    isExam = true,
                    startTime = userSelectedExam.startTime,
                    endTime = userSelectedExam.endTime,
                    isUnselectedElective = false
                )
            }

            // 2) 考査の科目が選択科目グループ名（origin: 例「地歴選」「理選」）と一致するかチェック
            for (exam in matchingExams) {
                val originKey = userElectives.keys.find { isSubjectMatch(it, exam.subject) }
                if (originKey != null) {
                    val userChoice = userElectives[originKey]?.trim() ?: ""
                    if (userChoice.isNotBlank()) {
                        val classroom = resolveExamClassroom(exam.classroom, classGroup, userChoice)
                        return createPeriodSchedule(
                            period = period,
                            subject = userChoice,
                            classroom = classroom,
                            isChanged = false,
                            isExam = true,
                            startTime = exam.startTime,
                            endTime = exam.endTime,
                            isUnselectedElective = false
                        )
                    }
                }
            }

            // 3) ユーザーが受講する科目に該当しない場合（未選択、または自分の選択科目でないところ）
            val distinctSubjects = matchingExams.map { it.subject.trim() }.filter { it.isNotBlank() }.distinct()
            val firstSubject = distinctSubjects.firstOrNull() ?: ""
            val firstExam = matchingExams.first()
            val classroom = resolveExamClassroom(firstExam.classroom, classGroup, firstExam.subject)

            // 必修共通科目かどうかを判定（英語W, 現代文, 英語R, 英語長文, 古典, HR など、または $hr 指定）
            val isCommon = distinctSubjects.size == 1 && (isCommonExamSubject(distinctSubjects.first()) || firstExam.classroom.contains("\$hr", ignoreCase = true))

            return createPeriodSchedule(
                period = period,
                subject = firstSubject,
                classroom = classroom,
                isChanged = false,
                isExam = true,
                startTime = firstExam.startTime,
                endTime = firstExam.endTime,
                isUnselectedElective = !isCommon // 自分の選択科目でないところは灰色で表示
            )
        }

        // 0.7 Check 12/11〜1/29 クラス別3限時間割
        val winterRowsForDate = winterSchedulesByDate[month to day]
        val useWinterSchedule = (winterRowsForDate != null) || (isWinterSchedulePeriod(date) && winterClassSchedule.isNotEmpty())

        // 0.8 Check 特別時程時間割 (Special Schedule: date, period, subject, start_time, end_time)
        val specialRows = if (useWinterSchedule) emptyList() else (specialSchedulesByDate[month to day]?.filter { it.period == period } ?: emptyList())
        var specialRow = specialRows.firstOrNull()
        var specialStartTime = ""
        var specialEndTime = ""

        // 1. Initial resolution from 12/11-1/29 Schedule, Special Schedule, Common Schedule or Default Pattern
        var currentSubject: String
        var currentOrigin: String

        if (useWinterSchedule) {
            if (date.dayOfWeek == DayOfWeek.SUNDAY || isHoliday(date)) {
                currentSubject = ""
                currentOrigin = ""
            } else if (period in 1..3) {
                val winterRow = winterRowsForDate?.find {
                    val wId = it.classId.replace("組", "").trim()
                    wId == rawClassId || it.classId.trim() == classGroup.id.trim() || wId == classGroup.section.trim()
                }
                val rawCode = winterRow?.periods?.getOrNull(period - 1)?.trim() ?: ""
                if (rawCode.isNotBlank()) {
                    val (decodedSub, decodedOrig) = decodeSubjectCode(rawCode, classGroup.id, period, date)
                    currentSubject = decodedSub
                    currentOrigin = decodedOrig
                } else {
                    currentSubject = ""
                    currentOrigin = ""
                }
            } else {
                // 12/11〜1/29は3限までの時間割
                currentSubject = ""
                currentOrigin = ""
            }
        } else if (specialRow != null) {
            val (decodedSub, decodedOrig) = decodeSubjectCode(specialRow.subject, classGroup.id, period, date)
            currentSubject = decodedSub
            currentOrigin = decodedOrig
            specialStartTime = specialRow.startTime
            specialEndTime = specialRow.endTime
        } else {
            val commonRow = commonSchedulesByDate[month to day]
            val periodIndex = period - 1
            val rawCode = commonRow?.periodCodes?.getOrNull(periodIndex)?.trim() ?: ""

            if (rawCode.isNotBlank()) {
                val (decodedSub, decodedOrig) = decodeSubjectCode(rawCode, classGroup.id, period, date)
                currentSubject = decodedSub
                currentOrigin = decodedOrig
            } else if (commonRow != null) {
                currentSubject = ""
                currentOrigin = ""
            } else {
                val dowJp = getDayOfWeekJp(date.dayOfWeek)
                if (date.dayOfWeek == DayOfWeek.SUNDAY || isHoliday(date)) {
                    currentSubject = ""
                    currentOrigin = ""
                } else {
                    val base = findSubjectInBasicSchedule(classGroup.id, "A", dowJp, period, date)
                    currentSubject = base
                    currentOrigin = base
                }
            }
        }

        // Apply elective selection for initial subject
        var resolvedSubject = resolveWithElectives(currentSubject, currentOrigin, userElectives)
        var isChangedByNotification = false

        // 2. Check 講座変更 (Course Change Notifications)
        val matchingCourseChange = courseChangesByDate[month to day]?.find { change ->
            change.period == period &&
            (change.previousCourse.isNotBlank() && (
                resolvedSubject.trim().equals(change.previousCourse.trim(), ignoreCase = true) ||
                currentSubject.trim().equals(change.previousCourse.trim(), ignoreCase = true) ||
                currentOrigin.trim().equals(change.previousCourse.trim(), ignoreCase = true) ||
                resolvedSubject.contains(change.previousCourse.trim(), ignoreCase = true) ||
                currentSubject.contains(change.previousCourse.trim(), ignoreCase = true)
            ))
        }

        if (matchingCourseChange != null) {
            val (newSub, newOrig) = decodeSubjectCode(matchingCourseChange.newCourse.trim(), classGroup.id, period, date)
            resolvedSubject = resolveWithElectives(newSub, newOrig, userElectives)
            currentOrigin = if (newOrig.isNotBlank()) newOrig else newSub
            isChangedByNotification = true
        }

        // 3. Check 時間割変更届 (Timetable Change Notifications)
        val matchingTimetableChanges = timetableChangesByDate[month to day]?.filter { change ->
            change.period == period &&
            (change.classId.trim() == "0" || change.classId.trim() == "全" ||
             change.classId.trim() == classGroup.id.trim() ||
             change.classId.replace("組", "").trim() == rawClassId ||
             change.classId.trim() == classGroup.section.trim())
        } ?: emptyList()

        if (matchingTimetableChanges.isNotEmpty()) {
            val specificChange = matchingTimetableChanges.find { it.classId.trim() != "0" && it.classId.trim() != "全" }
                ?: matchingTimetableChanges.last()
            val rawChangeSubject = specificChange.subject.trim()
            val (decodedSub, decodedOrig) = decodeSubjectCode(rawChangeSubject, classGroup.id, period, date)
            resolvedSubject = resolveWithElectives(decodedSub, decodedOrig, userElectives)
            currentOrigin = if (decodedOrig.isNotBlank()) decodedOrig else decodedSub
            isChangedByNotification = true
        }

        // 3.5 Check 土曜講習 (Saturday Lecture Schedule Changes)
        val isSaturday = (date.dayOfWeek == DayOfWeek.SATURDAY)
        if (isSaturday) {
            val hasSaturdayChange = specialRows.isNotEmpty() ||
                matchingTimetableChanges.isNotEmpty() ||
                matchingCourseChange != null ||
                (!useWinterSchedule && commonSchedulesByDate[month to day]?.periodCodes?.getOrNull(period - 1)?.isNotBlank() == true)

            val candidateSubjects: List<String> = when {
                matchingTimetableChanges.isNotEmpty() -> {
                    val classSpecific = matchingTimetableChanges.filter { it.classId.trim() != "0" && it.classId.trim() != "全" }
                    val targetChanges = if (classSpecific.isNotEmpty()) classSpecific else matchingTimetableChanges
                    targetChanges.map { decodeSubjectCode(it.subject.trim(), classGroup.id, period, date).first }
                }
                matchingCourseChange != null -> listOf(resolvedSubject.ifBlank { currentSubject }.trim())
                specialRows.isNotEmpty() -> specialRows.map { decodeSubjectCode(it.subject, classGroup.id, period, date).first }
                else -> listOf(resolvedSubject.ifBlank { currentSubject }.trim())
            }.filter { it.isNotBlank() }

            val explicitOrigins = (candidateSubjects + listOfNotNull(
                if (matchingTimetableChanges.isEmpty() && matchingCourseChange == null) currentOrigin else null
            )).map { normalizeSaturdayLectureName(it) }.filter { it.isNotBlank() }

            val hasGenericSatPrefix = candidateSubjects.any { c ->
                val t = c.trim()
                t.startsWith("土曜講習") || t.startsWith("土講")
            } || (matchingTimetableChanges.isEmpty() && matchingCourseChange == null &&
                (currentOrigin.trim().startsWith("土曜講習") || currentOrigin.trim().startsWith("土講")))

            val detectedSpecificSubjects = linkedSetOf<String>()
            candidateSubjects.forEach { c ->
                detectedSpecificSubjects.addAll(extractSaturdayLectureSubjects(c))
            }

            val isBlankWithSatChange = hasSaturdayChange && period in 1..4 && candidateSubjects.isEmpty()

            val isSaturdayLectureSlot = explicitOrigins.isNotEmpty() ||
                hasGenericSatPrefix ||
                (hasSaturdayChange && detectedSpecificSubjects.isNotEmpty()) ||
                isBlankWithSatChange

            if (isSaturdayLectureSlot) {
                val satOrigin = explicitOrigins.firstOrNull()
                    ?: detectedSpecificSubjects.firstNotNullOfOrNull { satOriginForSubject(it) }
                    ?: if (period in 1..4) "土曜講習${toCircledNumber(period)}" else ""

                if (satOrigin.isNotBlank()) {
                    currentOrigin = satOrigin
                    val offeredOptions: Set<String> = if (detectedSpecificSubjects.isNotEmpty()) {
                        detectedSpecificSubjects
                    } else {
                        allOptionsForSatOrigin(satOrigin)
                    }

                    val userChoice = userElectives[satOrigin]?.trim() ?: ""
                    when {
                        userChoice == "なし" -> {
                            resolvedSubject = ""
                            specialStartTime = ""
                            specialEndTime = ""
                        }
                        userChoice.isNotBlank() -> {
                            val isOffered = offeredOptions.any { isSubjectMatch(it, userChoice) }
                            if (isOffered) {
                                resolvedSubject = userChoice
                                // 複数の特別時程行がある場合、一致する行の開始・終了時刻を優先
                                val matchedSpecialRow = specialRows.find { row ->
                                    val decoded = decodeSubjectCode(row.subject, classGroup.id, period, date).first
                                    extractSaturdayLectureSubjects(decoded).any { isSubjectMatch(it, userChoice) } ||
                                        isSubjectMatch(decoded, userChoice)
                                }
                                if (matchedSpecialRow != null) {
                                    specialRow = matchedSpecialRow
                                    specialStartTime = matchedSpecialRow.startTime
                                    specialEndTime = matchedSpecialRow.endTime
                                }
                            } else {
                                // 当日開講されていない選択肢を選んでいる場合は何も表示しない
                                resolvedSubject = ""
                                specialStartTime = ""
                                specialEndTime = ""
                            }
                        }
                        else -> {
                            // 未選択の場合も何も表示しない
                            resolvedSubject = ""
                            specialStartTime = ""
                            specialEndTime = ""
                        }
                    }
                }
            }
        }

        // 4. Resolve classroom from CSV (選択科目 name column)
        val isEmptyOrNone = resolvedSubject.isBlank() || resolvedSubject == "なし" || resolvedSubject == "授業なし" || resolvedSubject == "空き"
        val classroom = if (isEmptyOrNone) "" else resolveClassroom(resolvedSubject, currentOrigin, classGroup)

        // 共通科目またはHR教室の授業（自教室）は選択コマではなく共通必修のため未選択扱いしない
        val isCommon = isCommonSubject(resolvedSubject, currentOrigin) ||
            classroom.contains("組教室") || classroom == "HR教室" || classroom == "自教室"

        // 選択科目のコマだが未選択（自分の選択科目が未指定）かどうかを判定（ユニークなorigin一覧で高速判定）
        val isSatOrigin = currentOrigin.startsWith("土曜講習") || currentOrigin.startsWith("土講")
        val isElectiveSlot = !isCommon && (isSatOrigin || distinctElectiveOrigins.any { origin ->
            isSubjectMatch(origin, currentSubject) || (currentOrigin.isNotBlank() && isSubjectMatch(origin, currentOrigin))
        })
        val isUserChosen = userElectives.values.any { isSubjectMatch(it, resolvedSubject) } ||
            (isEmptyOrNone && !userElectives[currentOrigin].isNullOrBlank())
        val isUnselectedElective = isElectiveSlot && !isUserChosen

        return createPeriodSchedule(
            period = period,
            subject = resolvedSubject,
            classroom = classroom,
            isChanged = isChangedByNotification,
            isExam = false,
            isSpecialSchedule = (specialRow != null),
            startTime = specialStartTime,
            endTime = specialEndTime,
            isUnselectedElective = isUnselectedElective
        )
    }

    /**
     * 考査において全員共通（必修）の科目かどうかを判定。
     * 英語W, 現代文, 英語R, 英語長文, 古典, HR などの共通科目は true。
     * 選択科目またはマッピング対象の科目は false。
     */
    fun isCommonExamSubject(subjectName: String): Boolean {
        val s = subjectName.trim()
        if (s.isBlank()) return false
        val commonExamSubjects = listOf(
            "英語W", "英語Wt", "現代文", "英語R", "英語長文", "英語長", "古典", "HR", "LHR", "ホームルーム"
        )
        if (commonExamSubjects.any { it.equals(s, ignoreCase = true) }) return true

        val isElectiveOrMapped = electives.any { isSubjectMatch(it.elective, s) } ||
                subjectMappings.any { isSubjectMatch(it.source, s) || isSubjectMatch(it.target, s) } ||
                s == "現世読" ||
                ScienceLType.fromSubject(s) != null ||
                s.contains("理科演習L") ||
                s.contains("物L") || s.contains("化L") || s.contains("生L") || s.contains("地L")
        return !isElectiveOrMapped
    }

    private fun decodeSubjectCode(
        code: String,
        classId: String,
        currentPeriod: Int,
        date: LocalDate? = null
    ): Pair<String, String> {
        val trimmed = code.trim()
        if (trimmed.isBlank()) return Pair("", "")

        // Check if code matches pattern e.g. "A月1", "B火3", "C土2", "A金6"
        val patternRegex = Regex("""([A-Za-z])(月|火|水|木|金|土|日)(\d+)""")
        val match = patternRegex.find(trimmed)
        if (match != null) {
            val type = match.groupValues[1].uppercase()
            val dow = match.groupValues[2]
            val targetPeriod = match.groupValues[3].toIntOrNull() ?: currentPeriod
            val found = findSubjectInBasicSchedule(classId, type, dow, targetPeriod, date)
            return Pair(found, found)
        }
        return Pair(trimmed, trimmed)
    }

    private fun resolveWithElectives(
        subject: String,
        origin: String,
        userElectives: Map<String, String>
    ): String {
        val s = subject.trim()
        val o = origin.trim()
        if (s.isBlank() && o.isBlank()) return ""

        // 1. Direct match in userElectives with subject
        if (userElectives.containsKey(s)) {
            val choice = userElectives[s]
            if (!choice.isNullOrBlank()) return choice
        }

        // 2. Direct match in userElectives with origin
        if (o.isNotBlank() && userElectives.containsKey(o)) {
            val choice = userElectives[o]
            if (!choice.isNullOrBlank()) return choice
        }

        // 3. Subject-match (exact or stripped numbering suffix) in userElectives keys
        for ((key, value) in userElectives) {
            if (value.isBlank()) continue
            if (isSubjectMatch(key, s) || (o.isNotBlank() && isSubjectMatch(key, o))) {
                return value
            }
        }

        // 4. Check if subject or origin matches an origin in electives CSV
        // If user has chosen one of the electives for this origin, return it.
        // If user has NOT chosen any elective, DO NOT arbitrarily fall back to the first elective;
        // return the original subject/code instead.
        val hasMatchingOrigin = distinctElectiveOrigins.any {
            isSubjectMatch(it, s) || (o.isNotBlank() && isSubjectMatch(it, o))
        }
        if (hasMatchingOrigin) {
            val matchingElectives = electives.filter {
                isSubjectMatch(it.origin, s) || (o.isNotBlank() && isSubjectMatch(it.origin, o))
            }
            if (matchingElectives.isNotEmpty()) {
                val userSelected = matchingElectives.find { el ->
                    userElectives.values.any { isSubjectMatch(it, el.elective) }
                }
                if (userSelected != null) {
                    return userSelected.elective.trim()
                }
                // ユーザーが未選択の場合は勝手にフォールバックせず元のコード (s または o) をそのまま表示
                return if (s.isNotBlank()) s else o
            }
        }

        return if (s.isNotBlank()) s else o
    }

    private fun isCommonSubject(subjectName: String, originName: String): Boolean {
        val targets = listOf(
            "現代文", "現読", "古典", "古講", "英語R", "英語長", "長",
            "英語W", "英語Wt", "W", "Wt", "W/Wt", "英語W/Wt", "HR", "LHR", "ホームルーム", "進路HR",
            "IbA", "iV", "ⅠbA", "ⅠV", "IV", "Ib", "IA", "IIb", "Ⅱb",
            "現文", "英長", "英W", "英Wt", "IBA", "IBA Ⅳ", "IBA IV",
            "探究", "総探", "総合探究", "総合的な探究の時間", "学問発見講座", "始業式", "終業式", "式典"
        )
        val s = subjectName.trim()
        val o = originName.trim()
        if (s.isBlank() && o.isBlank()) return false

        return targets.any { target ->
            s.equals(target, ignoreCase = true) ||
            o.equals(target, ignoreCase = true) ||
            s.startsWith(target, ignoreCase = true) ||
            o.startsWith(target, ignoreCase = true) ||
            (target.length >= 2 && (s.contains(target, ignoreCase = true) || o.contains(target, ignoreCase = true)))
        }
    }

    private fun resolveClassroom(
        subjectName: String,
        originName: String,
        classGroup: ClassGroup
    ): String {
        val s = subjectName.trim()
        if (s.isBlank() || s == "なし" || s == "授業なし" || s == "空き" || s == "-") return ""

        if (s.equals("\$hr", ignoreCase = true) || originName.trim().equals("\$hr", ignoreCase = true)) {
            val classNum = classGroup.id.replace("組", "").trim().ifBlank {
                classGroup.name.replace("組", "").trim()
            }
            return if (classNum.isNotBlank()) "${classNum}組" else classGroup.name.ifBlank { "HR教室" }
        }

        val matching = electives.find {
            it.elective.trim().equals(s, ignoreCase = true)
        } ?: electives.find {
            originName.isNotBlank() && it.origin.trim().equals(originName.trim(), ignoreCase = true) &&
            it.elective.trim().contains(s, ignoreCase = true)
        }

        if (matching != null && matching.name.isNotBlank()) {
            return formatClassroomName(matching.name)
        }

        // 共通科目のフォールバック（O組教室）
        if (isCommonSubject(s, originName)) {
            val ownClassroom = if (classGroup.name.isNotBlank()) {
                "${classGroup.name}教室"
            } else if (classGroup.id.isNotBlank()) {
                "${classGroup.id}組教室"
            } else {
                ""
            }
            if (ownClassroom.isNotBlank()) {
                return ownClassroom
            }
        }

        return "-"
    }

    /**
     * CSVおよび基本時間割から利用可能な全科目名の一覧を取得
     */
    fun getAllKnownSubjects(): List<String> {
        val set = linkedSetOf<String>()
        // 1. 基本時間割（前期・後期）および 12/11〜1/29 時間割に登場する科目
        (basicClassSchedule + secondTermClassSchedule).forEach { row ->
            row.periods.forEach { p ->
                val clean = p.trim()
                if (clean.isNotBlank() && !clean.matches(Regex("""[A-Za-z][月火水木金土日]\d"""))) {
                    set.add(clean)
                }
            }
        }
        winterClassSchedule.forEach { row ->
            row.periods.forEach { p ->
                val clean = p.trim()
                if (clean.isNotBlank() && !clean.matches(Regex("""[A-Za-z][月火水木金土日]\d"""))) {
                    set.add(clean)
                }
            }
        }
        // 2. 選択科目CSVに登場する科目
        electives.forEach { el ->
            if (el.origin.isNotBlank()) set.add(el.origin.trim())
            if (el.elective.isNotBlank()) set.add(el.elective.trim())
        }
        // 3. 時間割変更届・講座変更CSVに登場する科目
        timetableChanges.forEach { if (it.subject.isNotBlank()) set.add(it.subject.trim()) }
        courseChanges.forEach {
            if (it.previousCourse.isNotBlank()) set.add(it.previousCourse.trim())
            if (it.newCourse.isNotBlank()) set.add(it.newCourse.trim())
        }
        // 4. 標準教科パレット
        SubjectColorDefaults.defaultSubjectColors.keys.forEach {
            set.add(it)
        }
        return set.toList()
    }

    /**
     * 12/11〜1/29 の3限特別期間かどうかを判定。
     */
    fun isWinterSchedulePeriod(date: LocalDate): Boolean {
        val m = date.monthValue
        val d = date.dayOfMonth
        return (m == 12 && d in 11..31) || (m == 1 && d in 1..29)
    }

    /**
     * 10月6日以降（後期）かどうかを判定。
     * 日本の学制における後期（10月6日〜12月31日、および翌年1月1日〜3月31日）を対象とします。
     */
    fun isSecondTerm(date: LocalDate): Boolean {
        val m = date.monthValue
        val d = date.dayOfMonth
        return (m == 10 && d >= 6) || m in 11..12 || m in 1..3
    }

    private fun findSubjectInBasicSchedule(
        classId: String,
        type: String,
        dayOfWeekJp: String,
        period: Int,
        date: LocalDate? = null
    ): String {
        val rawId = classId.replace("組", "").trim()
        val scheduleList = if (date != null && isSecondTerm(date) && secondTermClassSchedule.isNotEmpty()) {
            secondTermClassSchedule
        } else {
            basicClassSchedule
        }
        val row = scheduleList.find {
            val rId = it.classId.trim().replace("組", "")
            (rId == rawId || rId == classId) && it.type.equals(type, ignoreCase = true) && it.dayOfWeek == dayOfWeekJp
        } ?: scheduleList.find {
            it.classId == "1" && it.type.equals(type, ignoreCase = true) && it.dayOfWeek == dayOfWeekJp
        }

        val periodIdx = period - 1
        return if (periodIdx >= 0) row?.periods?.getOrNull(periodIdx)?.trim() ?: "" else ""
    }

    /**
     * 指定された日の最大時限数を取得（通常は5限、特別時程や考査で6限や7限があればその最大値）
     */
    fun getMaxPeriodsForDate(date: LocalDate): Int {
        val m = date.monthValue
        val d = date.dayOfMonth
        val maxSpecial = specialSchedulesByDate[m to d]?.maxOfOrNull { it.period } ?: 5
        val maxExam = examSchedulesByDate[m to d]?.maxOfOrNull { it.period } ?: 5
        val maxChange = timetableChangesByDate[m to d]?.maxOfOrNull { it.period } ?: 5
        return maxOf(5, maxSpecial, maxExam, maxChange)
    }

    private fun getDayOfWeekJp(dow: DayOfWeek): String {
        return when (dow) {
            DayOfWeek.MONDAY -> "月"
            DayOfWeek.TUESDAY -> "火"
            DayOfWeek.WEDNESDAY -> "水"
            DayOfWeek.THURSDAY -> "木"
            DayOfWeek.FRIDAY -> "金"
            DayOfWeek.SATURDAY -> "土"
            DayOfWeek.SUNDAY -> "日"
        }
    }

    fun isHoliday(date: LocalDate): Boolean {
        return holidaysByDate[date.monthValue to date.dayOfMonth]?.holiday?.isNotBlank() == true
    }

    fun getHolidayName(date: LocalDate): String? {
        val h = holidaysByDate[date.monthValue to date.dayOfMonth]?.holiday
        return if (!h.isNullOrBlank()) h else null
    }

    fun getEventForDate(date: LocalDate): String {
        val m = date.monthValue
        val d = date.dayOfMonth
        val eventList = mutableListOf<String>()
        val holidayName = getHolidayName(date)
        if (holidayName != null) {
            eventList.add("$holidayName (祝日)")
        }

        val matchingEvents = eventsByDate[m to d]
        if (!matchingEvents.isNullOrEmpty()) {
            matchingEvents.forEach { if (it.event.isNotBlank()) eventList.add(it.event) }
        }

        val combined = eventList.joinToString(" / ")
        return formatEventText(combined)
    }

    fun getAdditionalEventsForDate(date: LocalDate): List<AdditionalEventRow> {
        return additionalEventsByDate[date.monthValue to date.dayOfMonth].orEmpty()
    }

    /**
     * Creates PeriodSchedule with clean theme colors and actual CSV classroom (no mock data).
     */
    fun isExamOrSpecialDate(date: LocalDate): Boolean {
        val key = date.monthValue to date.dayOfMonth
        return (examSchedulesByDate[key]?.isNotEmpty() == true) ||
               (specialSchedulesByDate[key]?.isNotEmpty() == true)
    }

    private fun createPeriodSchedule(
        period: Int,
        subject: String,
        classroom: String,
        isChanged: Boolean = false,
        isExam: Boolean = false,
        isSpecialSchedule: Boolean = false,
        startTime: String = "",
        endTime: String = "",
        isUnselectedElective: Boolean = false
    ): PeriodSchedule {
        val rawSub = subject.trim()
        val sub = if (rawSub == "なし" || rawSub == "授業なし" || rawSub == "空き") "" else rawSub

        val (finalStartTime, finalEndTime) = when {
            sub.isBlank() || sub == "-" -> "" to ""
            startTime.isNotBlank() || endTime.isNotBlank() -> startTime to endTime
            else -> com.example.model.StandardPeriodTimes.getTimes(period) ?: ("" to "")
        }

        if (sub.isBlank()) {
            return PeriodSchedule(
                period = period,
                subject = "",
                classroom = "",
                teacher = "",
                memo = "",
                colorHex = 0xFF5C6BC0,
                isChanged = isChanged,
                isExam = isExam,
                isSpecialSchedule = isSpecialSchedule,
                startTime = "",
                endTime = "",
                isUnselectedElective = isUnselectedElective
            )
        }

        val colorHex = if (sub.isNotBlank()) {
            SubjectColorDefaults.getColorForSubject(sub)
        } else {
            0xFF5C6BC0
        }

        return PeriodSchedule(
            period = period,
            subject = sub,
            classroom = classroom,
            teacher = "",
            memo = "",
            colorHex = colorHex,
            isChanged = isChanged,
            isExam = isExam,
            isSpecialSchedule = isSpecialSchedule,
            startTime = finalStartTime,
            endTime = finalEndTime,
            isUnselectedElective = isUnselectedElective
        )
    }

    @androidx.annotation.VisibleForTesting
    fun setBasicClassScheduleForTesting(list: List<BasicClassScheduleRow>) {
        this.basicClassSchedule = list
    }

    @androidx.annotation.VisibleForTesting
    fun setElectivesForTesting(list: List<ElectiveItemRow>) {
        this.electives = list
        val baseOrigins = list.map { it.origin.trim() }.filter { it.isNotBlank() }
        this.distinctElectiveOrigins = (baseOrigins + SATURDAY_LECTURE_ORIGINS + "土曜講習").distinct()
    }

    @androidx.annotation.VisibleForTesting
    fun setExamScheduleForTesting(list: List<ExamScheduleRow>) {
        this.examSchedules = list
        this.examSchedulesByDate = list.groupBy { it.month to it.day }
    }

    @androidx.annotation.VisibleForTesting
    fun setSpecialScheduleForTesting(list: List<SpecialScheduleRow>) {
        this.specialSchedules = list
        this.specialSchedulesByDate = list.groupBy { it.month to it.day }
    }

    @androidx.annotation.VisibleForTesting
    fun setSecondTermScheduleForTesting(list: List<BasicClassScheduleRow>) {
        this.secondTermClassSchedule = list
    }

    @androidx.annotation.VisibleForTesting
    fun setTimetableChangesForTesting(list: List<TimetableChangeNotificationRow>) {
        this.timetableChanges = list
        this.timetableChangesByDate = list.groupBy { it.month to it.day }
    }

    @androidx.annotation.VisibleForTesting
    fun setAdditionalEventsForTesting(list: List<AdditionalEventRow>) {
        this.additionalEvents = list
        this.additionalEventsByDate = list.groupBy { it.month to it.day }
    }

    @androidx.annotation.VisibleForTesting
    fun setWinterClassScheduleForTesting(list: List<WinterClassScheduleRow>) {
        this.winterClassSchedule = list
        this.winterSchedulesByDate = list.groupBy { it.month to it.day }
    }
}
