package com.example.data.csv

/**
 * 6種類のCSVデータモデル
 */

// 1. クラス別時間割
// class, type, day_of_week, first_period, second_period, third_period, fourth_period, fifth_period
data class BasicClassScheduleRow(
    val classId: String,
    val type: String,          // A, B, C, etc.
    val dayOfWeek: String,     // 月, 火, 水, 木, 金, 土, 日
    val periods: List<String>  // [1限, 2限, 3限, 4限, 5限]
)

// 2. 時間割（予定・共通）
// dates, first_period, second_period, third_period, fourth_period, fifth_period
data class CommonScheduleRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val periodCodes: List<String> // ["A月1", "A月2", "A月3", "A月4", "A月5"] or ["C土1", "学問発見講座", ...]
)

// 3. 選択科目
// origin, electives, name
data class ElectiveItemRow(
    val origin: String,     // 例: "数Ⅱ S/La", "A1", "E1"
    val elective: String,   // 例: "ⅡLa①", "現読①"
    val name: String        // 例: "1組", "2組", "B31", "大講義室", "PC教室"
) {
    val className: String get() = name
}

// 4. 行事予定表
// dates, events
data class EventRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val event: String
)

// 4.5. 追加行事予定
// dates, contents, light_color, dark_color
data class AdditionalEventRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val contents: String,
    val lightColorHex: String = "",
    val darkColorHex: String = ""
)

// 5. 祝日
// dates, holidays
data class HolidayRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val holiday: String
)

// 6. 更新情報
// versions, dates, contents
data class UpdateHistoryRow(
    val version: String,
    val dateStr: String,
    val contents: String
)

// アプリ更新案内情報 (ver, info, link)
data class AppUpdateInfo(
    val version: String,
    val info: String,
    val link: String = ""
) {
    val effectiveLink: String
        get() = buildDownloadUrl(version, link)

    /**
     * この更新情報のバージョンが現在のアプリバージョン (currentVersion) よりも新しいかを判定する
     */
    fun isNewerThan(currentVersion: String): Boolean {
        return isNewerVersion(version, currentVersion)
    }

    companion object {
        /**
         * バージョン番号から最新のAPKダウンロードURLを自動取得・生成する
         * バージョン番号のみが異なる GitHub Releases 形式に対応
         */
        fun buildDownloadUrl(version: String, baseLink: String? = null): String {
            val cleanVer = version.trim()
                .replace(Regex("""^(version|ver|v)\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
            val trimmedBase = baseLink?.trim() ?: ""

            if (trimmedBase.isBlank()) {
                return if (cleanVer.isNotBlank()) {
                    "https://github.com/Neunte0118/TimetableAppsForAndroid/releases/download/v$cleanVer/timetable-app-v$cleanVer.apk"
                } else ""
            }

            // 本アプリのリポジトリの GitHub Releases URL、または /releases/download/ 形式のURL
            if (trimmedBase.contains("github.com/Neunte0118/TimetableAppsForAndroid/releases") ||
                trimmedBase.contains("/releases/download/")) {
                return "https://github.com/Neunte0118/TimetableAppsForAndroid/releases/download/v$cleanVer/timetable-app-v$cleanVer.apk"
            }

            // ベースURL内にバージョン番号パターン（v1.2.3や1.2.3など）が含まれる場合、最新バージョンで自動置換
            val versionPattern = Regex("""v?\d+(\.\d+)+""")
            if (cleanVer.isNotBlank() && versionPattern.containsMatchIn(trimmedBase)) {
                return trimmedBase.replace(versionPattern) { match ->
                    if (match.value.startsWith("v", ignoreCase = true)) "v$cleanVer" else cleanVer
                }
            }

            return trimmedBase
        }
        /**
         * latest が current よりも新しいバージョンであるかをセマンティック比較する
         * - "v1.0.0", "ver 1.0" などのプレフィックスに対応
         * - "1.0" と "1.0.0" などの欠損桁は 0 埋めして同一バージョンとして比較
         * - 単なる不一致 (!=) ではなく、最新バージョンが現在バージョンを上回る場合のみ true を返す
         */
        fun isNewerVersion(latest: String, current: String): Boolean {
            val cleanLatest = latest.trim()
                .replace(Regex("""^(version|ver|v)\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
            val cleanCurrent = current.trim()
                .replace(Regex("""^(version|ver|v)\s*""", RegexOption.IGNORE_CASE), "")
                .trim()

            if (cleanLatest.isEmpty()) return false
            if (cleanLatest.equals(cleanCurrent, ignoreCase = true)) return false

            val latestParts = cleanLatest.split('.').map { part ->
                part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }
            val currentParts = cleanCurrent.split('.').map { part ->
                part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }

            val maxLen = maxOf(latestParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val vLatest = latestParts.getOrElse(i) { 0 }
                val vCurrent = currentParts.getOrElse(i) { 0 }
                if (vLatest > vCurrent) return true
                if (vLatest < vCurrent) return false
            }
            return false
        }
    }
}

// 7. 時間割変更届 (class 0 は全クラス)
// dates, classes, periods, subjects
data class TimetableChangeNotificationRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val classId: String,   // "0" = 全クラス, "1" ~ "9", etc.
    val period: Int,       // 1 ~ 5 (or more)
    val subject: String    // 変更後の教科・科目
)

// 8. 講座変更
// dates, periods, previous_course, new_course
data class CourseChangeNotificationRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val period: Int,           // 1 ~ 5 (or more)
    val previousCourse: String,// 変更前の講座名 (例: ⅡLb②)
    val newCourse: String      // 変更後の講座名 (例: 化S③)
)

// 9. 考査時間割
// dates, periods, subjects, start_time, end_time, classroom
data class ExamScheduleRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val period: Int,           // 1 ~ 7
    val subject: String,       // 考査科目名
    val startTime: String,     // 開始時間 (例: 8:50)
    val endTime: String,       // 終了時間 (例: 9:40)
    val classroom: String = "",// 教室（省略時は通常教室または空）
    val classId: String = "全" // クラスに関係なくテストがあるため原則不要（互換用デフォルト"全"）
)

// 10. 科目名対応表 (source -> target)
// source, target
data class SubjectMappingRow(
    val source: String, // 選択科目の講座記号 (例: ⅡLa①, 世特①, 生S①)
    val target: String  // 考査科目名・正式名称 (例: 数学ⅡL, 世界史特講, 生物講究)
)

/**
 * 特別時程時間割 (Special Schedule)
 * date, period, subject, start_time, end_time
 */
data class SpecialScheduleRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val period: Int,
    val subject: String,    // 例: "A火1"
    val startTime: String,  // 例: "8:50"
    val endTime: String     // 例: "9:40"
)

/**
 * 12/11〜1/29 クラス別3限時間割
 * 日付・クラス, 1組(1限,2限,3限) 〜 9組(1限,2限,3限)
 */
data class WinterClassScheduleRow(
    val dateStr: String,
    val month: Int,
    val day: Int,
    val classId: String,
    val periods: List<String> // [1限, 2限, 3限]
)

/**
 * 理科演習L 4科目の識別定義 (物理L, 化学L, 生物L, 地学L)
 */
enum class ScienceLType(val label: String, val shortName: String, val sortOrder: Int) {
    PHYSICS("物理L", "物L", 1),
    CHEMISTRY("化学L", "化L", 2),
    BIOLOGY("生物L", "生L", 3),
    GEOLOGY("地学L", "地L", 4);

    companion object {
        fun fromSubject(subject: String): ScienceLType? {
            val s = CsvNormalizer.normalizeSubject(subject)
            if (s.isBlank()) return null
            val hasL = s.contains("L", ignoreCase = true)
            if (!hasL) return null

            return when {
                s.contains("生物") || s == "生L" || s.startsWith("生L") -> BIOLOGY
                s.contains("物理") || s == "物L" || s.startsWith("物L") -> PHYSICS
                s.contains("化学") || s == "化L" || s.startsWith("化L") -> CHEMISTRY
                s.contains("地学") || s == "地L" || s.startsWith("地L") -> GEOLOGY
                else -> null
            }
        }
    }
}

/**
 * 外部CSV URL設定及び連携リンク設定
 */
data class CsvUrlsConfig(
    val commonScheduleUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=598100052&single=true&output=csv",
    val basicClassUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=886789577&single=true&output=csv",
    val electivesUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=1007938727&single=true&output=csv",
    val updatesUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=2022174384&single=true&output=csv",
    val eventsUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=1047451506&single=true&output=csv",
    val additionalEventsUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vR1dN6poNIpBsmis-JO2N2Hjiu96bkMuqs2fDtf1V3FH6iBs3BuQZVskaDq8n-xhoKEMdGYD-P5LscW/pub?gid=0&single=true&output=csv",
    val holidaysUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=652046519&single=true&output=csv",
    val timetableChangeSheetUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=963151426&single=true&output=csv",
    val courseChangeSheetUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=1632925210&single=true&output=csv",
    val examScheduleUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=436772895&single=true&output=csv",
    val subjectMappingUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=1612164498&single=true&output=csv",
    val specialScheduleUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=2041839281&single=true&output=csv",
    val secondTermClassUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=763994660&single=true&output=csv",
    val winterClassScheduleUrl: String = "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=88442133&single=true&output=csv",
    val reportUrl: String = "https://forms.gle/KiiEAds2vtjAmsZ97",
    val timetableChangeUrl: String = "https://docs.google.com/forms/d/e/1FAIpQLSfTOKMLJz896qfq7OKSv7TRwxxJxX4VIqXT4npLcGmqWNyBkg/viewform?usp=preview"
) {
    companion object {
        /**
         * Google Sheets の /pubhtml URL を CSV 取得用の /pub?...&output=csv 形式へ正規化する
         */
        fun normalizeCsvUrl(url: String): String {
            val trimmed = url.trim()
            if (trimmed.isBlank()) return ""
            if (!trimmed.contains("docs.google.com/spreadsheets/")) return trimmed
            var normalized = trimmed.replace("/pubhtml", "/pub")
            if (normalized.contains("/pub") && !normalized.contains("output=csv", ignoreCase = true)) {
                normalized += if (normalized.contains("?")) "&output=csv" else "?output=csv"
            }
            return normalized
        }
    }
}

/**
 * CSV同期結果
 */
data class CsvSyncStatus(
    val isSyncing: Boolean = false,
    val lastSyncTime: String? = null,
    val lastSyncSuccess: Boolean = true,
    val lastSyncMessage: String = "未同期（設定済みURLから同期可能）",
    val basicCount: Int = 0,
    val secondTermCount: Int = 0,
    val commonCount: Int = 0,
    val electiveCount: Int = 0,
    val eventCount: Int = 0,
    val additionalEventCount: Int = 0,
    val holidayCount: Int = 0,
    val updateCount: Int = 0,
    val timetableChangeCount: Int = 0,
    val courseChangeCount: Int = 0,
    val examCount: Int = 0,
    val subjectMappingCount: Int = 0,
    val specialScheduleCount: Int = 0,
    val winterClassScheduleCount: Int = 0
)
