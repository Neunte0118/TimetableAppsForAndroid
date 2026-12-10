package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.csv.CsvParser
import com.example.data.csv.CsvSyncManager
import com.example.data.csv.CsvUrlsConfig
import com.example.model.ClassGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WinterScheduleCsvTest {

    private val sampleCsv = """
        日付・クラス ,1組,,,2組,,,3組,,,4組,,,5組,,,6組,,,7組,,,8組,,,9組,,
        ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限 ,1限,2限 ,3限
        12月11日,,,,,,,,,,,,,現代文 3年,A2,HR,,,,,,,,,,,,
        12月12日,,,,,,,,,,,,,,,,,,,,,,,,,,,
    """.trimIndent()

    @Test
    fun parseWinterClassSchedule_parsesExactUserSampleFormat() {
        val parsed = CsvParser.parseWinterClassSchedule(sampleCsv)
        // 2 dates * 9 classes = 18 rows
        assertEquals(18, parsed.size)

        val dec11Class5 = parsed.find { it.month == 12 && it.day == 11 && it.classId == "5" }
        assertEquals(listOf("現代文 3年", "A2", "HR"), dec11Class5?.periods)

        val dec11Class1 = parsed.find { it.month == 12 && it.day == 11 && it.classId == "1" }
        assertEquals(listOf("", "", ""), dec11Class1?.periods)

        val dec12Class5 = parsed.find { it.month == 12 && it.day == 12 && it.classId == "5" }
        assertEquals(listOf("", "", ""), dec12Class5?.periods)
    }

    @Test
    fun resolvePeriodSchedule_usesWinterScheduleWithNormalCellStylingAnd3Periods() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = CsvSyncManager(context)

        val class5 = ClassGroup(id = "5", name = "5組", grade = 3, section = "5")
        val class1 = ClassGroup(id = "1", name = "1組", grade = 3, section = "1")

        // 後期時間割（通常5限）を設定しておき、12/11〜1/29に上書きされないことを検証
        val secondTermCsv = """
            class,type,day_of_week,first_period,second_period,third_period,fourth_period,fifth_period
            5,A,金,英語R,数特,古典,英語W,物理
            5,A,土,地総,英語長,生物,数学,体育
            1,A,金,数学,英語,国語,理科,社会
        """.trimIndent()
        manager.setSecondTermScheduleForTesting(CsvParser.parseBasicClassSchedule(secondTermCsv))

        val electivesCsv = """
            origin,electives,name
            A2,古講①,大講義室
            A2,現読①,5組
        """.trimIndent()
        manager.setElectivesForTesting(CsvParser.parseElectives(electivesCsv))
        manager.setWinterClassScheduleForTesting(CsvParser.parseWinterClassSchedule(sampleCsv))

        val dec11 = LocalDate.of(2026, 12, 11)
        val userElectives = mapOf("A2" to "古講①")

        // 5組 12/11 1限〜3限
        val p1 = manager.resolvePeriodSchedule(class5, dec11, 1, userElectives)
        assertEquals("現代文 3年", p1.subject)
        assertEquals("5組教室", p1.classroom)
        assertFalse(p1.isExam)
        assertFalse(p1.isSpecialSchedule)
        assertFalse(p1.isChanged)
        assertFalse(p1.isUnselectedElective)

        val p2 = manager.resolvePeriodSchedule(class5, dec11, 2, userElectives)
        assertEquals("古講①", p2.subject)
        assertEquals("大講義室", p2.classroom)
        assertFalse(p2.isExam)
        assertFalse(p2.isSpecialSchedule)
        assertFalse(p2.isUnselectedElective)

        // 選択科目未選択時は通常時間割同様に未選択扱い（灰色表示フラグ）になる
        val p2Unselected = manager.resolvePeriodSchedule(class5, dec11, 2, emptyMap())
        assertEquals("A2", p2Unselected.subject)
        assertTrue(p2Unselected.isUnselectedElective)

        val p3 = manager.resolvePeriodSchedule(class5, dec11, 3, userElectives)
        assertEquals("HR", p3.subject)
        assertEquals("5組教室", p3.classroom)
        assertFalse(p3.isExam)
        assertFalse(p3.isSpecialSchedule)
        assertFalse(p3.isUnselectedElective)

        // 4限・5限は3限までのため空
        val p4 = manager.resolvePeriodSchedule(class5, dec11, 4, userElectives)
        val p5 = manager.resolvePeriodSchedule(class5, dec11, 5, userElectives)
        assertEquals("", p4.subject)
        assertEquals("", p5.subject)

        // 1組（12/11はまだ未入力）は通常の後期時間割にフォールバックせず空
        val c1p1 = manager.resolvePeriodSchedule(class1, dec11, 1, emptyMap())
        assertEquals("", c1p1.subject)

        // 12/12（空白行）は全限空
        val dec12 = LocalDate.of(2026, 12, 12)
        val dec12p1 = manager.resolvePeriodSchedule(class5, dec12, 1, userElectives)
        assertEquals("", dec12p1.subject)

        // 1/30（期間外）は通常の後期時間割に戻る
        val jan30 = LocalDate.of(2027, 1, 30)
        val jan30p1 = manager.resolvePeriodSchedule(class5, jan30, 1, userElectives)
        assertEquals("地総", jan30p1.subject)

        // 12/11で時間割変更届がある場合は通常通り上書きされる
        manager.setTimetableChangesForTesting(
            CsvParser.parseTimetableChanges(
                """
                dates,classes,periods,subjects
                12月11日,5,1,英語R
                """.trimIndent()
            )
        )
        val changedP1 = manager.resolvePeriodSchedule(class5, dec11, 1, userElectives)
        assertEquals("英語R", changedP1.subject)
        assertTrue(changedP1.isChanged)
        assertFalse(changedP1.isExam)
        assertFalse(changedP1.isSpecialSchedule)
    }

    @Test
    fun defaultUrlsConfig_containsPublishedWinterScheduleUrl() {
        val config = CsvUrlsConfig()
        assertEquals(
            "https://docs.google.com/spreadsheets/d/e/2PACX-1vQSizltFHoOWYdi97m2q_x21-XHwaeeMTzbUk0jlWCZRAD-CmsGn9uKZQMe2rHbIxP7_pEekWK84yf9/pub?gid=88442133&single=true&output=csv",
            config.winterClassScheduleUrl
        )
    }
}
