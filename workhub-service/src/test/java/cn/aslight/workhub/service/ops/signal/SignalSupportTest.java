package cn.aslight.workhub.service.ops.signal;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 每分钟计数（REQ-8537152e）：归并时只留最近一个保留周期的分钟桶，结果要始终放得进事件表的 window_counts 列（TEXT）。 */
class SignalSupportTest {
    private static final int WINDOW_COUNTS_COLUMN_BYTES = 65_535;
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 19, 8, 0);

    @Test
    void anIncidentWithSignalsEveryMinuteForDaysKeepsOneRetentionOfBucketsWithinTheColumn() {
        String json = null;
        for (int minute = 0; minute < SignalSupport.MINUTE_COUNT_RETENTION * 3; minute++) {
            json = SignalSupport.mergeCounts(json, Map.of(SignalSupport.minuteKey(START.plusMinutes(minute)), 123_456L),
                    SignalSupport::minuteOf, SignalSupport.MINUTE_COUNT_RETENTION);
        }

        Map<String, Long> counts = SignalSupport.parseCounts(json);
        assertEquals(SignalSupport.MINUTE_COUNT_RETENTION + 1, counts.size(), "只留最新一分钟往回一个保留周期之内的桶");
        assertEquals(SignalSupport.minuteKey(START.plusMinutes(SignalSupport.MINUTE_COUNT_RETENTION * 2 - 1)),
                counts.keySet().iterator().next(), "最新的桶是第 " + (SignalSupport.MINUTE_COUNT_RETENTION * 3 - 1) + " 分钟，只留它往回 1440 分钟之内的");
        assertEquals(123_456L, counts.get(counts.keySet().iterator().next()));
        assertTrue(json.length() > 1000, "满一个保留周期早就不止 1000 个字符：这一列不能是 VARCHAR(1000)");
        assertTrue(json.length() <= WINDOW_COUNTS_COLUMN_BYTES, "放得进 TEXT 列");
    }

    @Test
    void evenTheLargestCountsForAWholeRetentionStayWithinTheColumn() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (int minute = 0; minute <= SignalSupport.MINUTE_COUNT_RETENTION; minute++) {
            counts.put(SignalSupport.minuteKey(START.plusMinutes(minute)), Long.MAX_VALUE);
        }

        String json = SignalSupport.mergeCounts(null, counts, SignalSupport::minuteOf, SignalSupport.MINUTE_COUNT_RETENTION);

        assertTrue(json.length() <= WINDOW_COUNTS_COLUMN_BYTES, "共 " + json.length() + " 个字符");
    }

    @Test
    void additionsAreSummedIntoTheSameMinuteAndOldBucketsAgeOutRelativeToTheNewest() {
        String json = SignalSupport.mergeCounts("{\"202612190800\":5}", Map.of("202612190800", 3L, "202612190801", 1L),
                SignalSupport::minuteOf, SignalSupport.MINUTE_COUNT_RETENTION);
        assertEquals(Map.of("202612190800", 8L, "202612190801", 1L), SignalSupport.parseCounts(json), "同一分钟累加");

        String daysLater = SignalSupport.mergeCounts(json, Map.of("202612220800", 1L), SignalSupport::minuteOf,
                SignalSupport.MINUTE_COUNT_RETENTION);
        assertEquals(Map.of("202612220800", 1L), SignalSupport.parseCounts(daysLater), "按最新的桶往回算，三天前的桶已经不在保留周期内");
    }

    @Test
    void taskTitleCarriesTheStableJobIdAndItsChineseName() {
        assertEquals("job#23 日终对账", SignalSupport.taskTitle(23L, " 日终对账 "));
        assertEquals("job#23", SignalSupport.taskTitle(23, "  "), "没有描述时只有编号");
    }

    @Test
    void onlyTaskSourcesCarryASubject() {
        assertEquals("job#23 日终对账", SignalSupport.subjectOf(SignalSupport.XXL_JOB_TASK, " job#23 日终对账 "));
        assertNull(SignalSupport.subjectOf("ELK", "job#23 日终对账"), "其余来源不给任务成分，指纹不变");
        assertNull(SignalSupport.subjectOf(SignalSupport.XXL_JOB_TASK, "  "), "空白标题按没有处理");
        assertNull(SignalSupport.subjectOf(null, "job#23 日终对账"));
    }

    @Test
    void channelSignalsShareOneFixedTemplateWhateverTheReason() {
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_TITLE, SignalSupport.fingerprintMessage(SignalSupport.XXL_JOB_TASK,
                SignalSupport.XXL_TASK_CHANNEL_TITLE, "数据库查询失败：SSH 隧道认证失败"), "通道不可用的信号换成标题本身，不按原因分指纹");
        assertEquals("又失败", SignalSupport.fingerprintMessage(SignalSupport.XXL_JOB_TASK, "job#23 日终对账", "又失败"),
                "任务失败的信号仍按异常归并");
        assertEquals("订单 123 扣款失败", SignalSupport.fingerprintMessage("ELK", "订单 123 扣款失败", "订单 123 扣款失败"),
                "其余来源的消息原样参与指纹");
        assertTrue(SignalSupport.isChannelSignal(SignalSupport.XXL_JOB_TASK, SignalSupport.XXL_TASK_CHANNEL_TITLE));
        assertFalse(SignalSupport.isChannelSignal(SignalSupport.XXL_JOB_TASK, "job#23 日终对账"));
    }
}
