package cn.aslight.workhub.service.notification;

import cn.aslight.workhub.dao.notification.NotificationMapper;
import cn.aslight.workhub.model.notification.NotificationEntity;
import cn.aslight.workhub.model.notification.NotificationResponse;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 站内信响应里的业务线名称（REQ-a4dda753）：页面据此把业务线显示成「名称（编码）」。 */
class NotificationServiceTest {

    @Test
    void listGivesTheBusinessLineNameNextToTheCode() {
        NotificationMapper mapper = mock(NotificationMapper.class);
        when(mapper.findByRecipient("alice", 50)).thenReturn(List.of(notification(1L, "BL000001"), notification(2L, "BL000012"),
                notification(3L, null)));
        NotificationService service = new NotificationService(mapper, mock(NotificationSchemaInitializer.class));

        assertEquals(java.util.Arrays.asList(null, null, null),
                service.list("alice", 50).stream().map(NotificationResponse::businessLineName).toList(), "没有名称来源时全是空");

        service.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000001", "保费分期")));

        List<NotificationResponse> responses = service.list("alice", 50);
        assertEquals("BL000001", responses.get(0).businessLineCode(), "编码照旧");
        assertEquals("保费分期", responses.get(0).businessLineName());
        assertNull(responses.get(1).businessLineName(), "主数据里没有的编码（如 BL000012）没有名称");
        assertNull(responses.get(2).businessLineCode());
        assertNull(responses.get(2).businessLineName(), "没有业务线的通知两样都是空");
    }

    private static NotificationEntity notification(Long id, String businessLineCode) {
        NotificationEntity entity = new NotificationEntity();
        entity.setId(id);
        entity.setRecipientUserName("alice");
        entity.setNotificationType("PATROL_NOTICE");
        entity.setTitle("通知 " + id);
        entity.setBusinessLineCode(businessLineCode);
        return entity;
    }
}
