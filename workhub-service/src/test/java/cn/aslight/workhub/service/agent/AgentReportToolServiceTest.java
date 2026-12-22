package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REQ-33693caf：报告提交工具返回给模型的说明不再提「员工预警级别」（数字员工没有预警级别，通报由巡检的通报策略决定）。 */
class AgentReportToolServiceTest {
    @Test
    void noteTellsWhereTheReportGoesWithoutMentioningEmployeeAlerts() {
        String created = AgentReportToolService.note(true);
        assertTrue(created.startsWith("报告已存档："), created);
        assertTrue(created.contains("自动在「需求管理 → 工单中心」建单"), created);
        assertFalse(created.contains("预警"), created);
        assertEquals("本轮已提交过相同内容的报告，未重复存档。", AgentReportToolService.note(false));
    }
}
