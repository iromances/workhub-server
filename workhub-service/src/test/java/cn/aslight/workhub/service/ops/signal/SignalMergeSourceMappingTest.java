package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * REQ-ac608c0d：事件行上的来源是读日志的地方，可以是 ELK 或华为云 LTS。归并只处理已登记的来源编码，
 * LTS 的行必须归到已登记的 ELK 来源上，否则会被当成未登记来源悄悄跳过、巡检里看不到。
 */
class SignalMergeSourceMappingTest {

    @Test
    void rowsFromEitherLogSourceBelongToTheRegisteredElkSignalSources() {
        assertEquals(SignalSourceService.ELK, SignalMergeService.sourceOf(row("ELK", "SYSTEM_ERROR")));
        assertEquals(SignalSourceService.ELK, SignalMergeService.sourceOf(row("LTS", "SYSTEM_ERROR")));
        assertEquals(SignalSourceService.ELK_SLOW_SQL, SignalMergeService.sourceOf(row("ELK", "SLOW_SQL")));
        assertEquals(SignalSourceService.ELK_SLOW_SQL, SignalMergeService.sourceOf(row("LTS", "SLOW_SQL")));
        assertEquals(SignalSourceService.ELK_SLOW_SQL, SignalMergeService.sourceOf(row("LTS", "slow_sql")));
    }

    @Test
    void otherSourcesKeepTheirOwnCodeIncludingUnknownOnes() {
        assertEquals("ACCOUNTING", SignalMergeService.sourceOf(row("ACCOUNTING", "SYSTEM_ERROR")));
        assertEquals("XXLJOB", SignalMergeService.sourceOf(row("XXLJOB", "SYSTEM_ERROR")));
        // 没有来源的行不归到任何来源；是否跳过由归并任务按已启用的来源判断。
        assertEquals("", SignalMergeService.sourceOf(row(null, "SYSTEM_ERROR")));
        assertEquals("", SignalMergeService.sourceOf(row("", "SLOW_SQL")));
    }

    private static SignalRowEntity row(String sourceType, String category) {
        SignalRowEntity row = new SignalRowEntity();
        row.setSourceType(sourceType);
        row.setEventCategory(category);
        return row;
    }
}
