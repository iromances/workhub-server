package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.FuncCallAuditMapper;
import cn.aslight.workhub.dao.ops.FuncCallSqlMapper;
import cn.aslight.workhub.model.ops.FuncCallAuditEntity;
import cn.aslight.workhub.model.ops.FuncCallModels.FuncCallAuditItem;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 函数调用审计条目里的业务线名称（REQ-a4dda753）：页面据此把业务线显示成「名称（编码）」。 */
class FunctionCallSqlServiceAuditNameTest {

    @Test
    void auditItemsCarryTheBusinessLineNameNextToTheCode() {
        FuncCallAuditMapper auditMapper = mock(FuncCallAuditMapper.class);
        FuncCallAuditEntity entity = new FuncCallAuditEntity();
        entity.setId(7L);
        entity.setSqlCode("OPS_DEMO");
        entity.setBusinessLineCode("BL000001");
        when(auditMapper.findPage(any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(List.of(entity));
        FunctionCallSqlService service = new FunctionCallSqlService(mock(FuncCallSqlMapper.class), auditMapper,
                mock(FuncCallSchemaInitializer.class), mock(FunctionCallService.class));
        service.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000001", "保费分期")));

        FuncCallAuditItem item = service.audits(null, null, null, null, null, 1, 20).items().getFirst();

        assertEquals("BL000001", item.businessLineCode(), "编码照旧");
        assertEquals("保费分期", item.businessLineName());
    }

    @Test
    void withoutAKnownNameTheItemStillWorks() {
        FuncCallAuditMapper auditMapper = mock(FuncCallAuditMapper.class);
        FuncCallAuditEntity entity = new FuncCallAuditEntity();
        entity.setId(8L);
        entity.setBusinessLineCode("BL000012");
        when(auditMapper.findPage(any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(List.of(entity));
        FunctionCallSqlService service = new FunctionCallSqlService(mock(FuncCallSqlMapper.class), auditMapper,
                mock(FuncCallSchemaInitializer.class), mock(FunctionCallService.class));

        FuncCallAuditItem item = service.audits(null, null, null, null, null, 1, 20).items().getFirst();

        assertEquals("BL000012", item.businessLineCode());
        assertNull(item.businessLineName(), "主数据里没有的编码没有名称");
    }
}
