package cn.aslight.workhub.controller.project;

import cn.aslight.workhub.model.project.BusinessLineAccessConfigResponse;
import cn.aslight.workhub.model.project.BusinessLineResponse;
import cn.aslight.workhub.model.project.BusinessLineSaveRequest;
import cn.aslight.workhub.service.project.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 项目控制器里业务线接口的权限与分页测试（REQ-f5c2ebde）。 */
class ProjectControllerTest {

    private ProjectService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(ProjectService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ProjectController(service)).build();
    }

    @Test
    void listBusinessLines_requiresSignInOnly() throws Exception {
        Method method = ProjectController.class.getMethod("listBusinessLines", String.class, Integer.class, Integer.class);
        // 各页面的业务线下拉都走这个查询，登录即可；未登录由 SecurityConfig 的 anyRequest().authenticated() 拦下。
        assertNull(method.getAnnotation(PreAuthorize.class), "业务线查询不应再要求业务线管理权限");
    }

    @Test
    void businessLineWriteEndpointsKeepTheirPermissions() throws Exception {
        assertPermission("syncBusinessLineInvolvedSystemsFromGit",
                "hasAuthority('project:business-line:sync-system') or hasAuthority('project:business-line:manage')", Long.class);
        assertPermission("createBusinessLine",
                "hasAuthority('project:business-line:create') or hasAuthority('project:business-line:manage')", BusinessLineSaveRequest.class);
        assertPermission("updateBusinessLine",
                "hasAuthority('project:business-line:update') or hasAuthority('project:business-line:manage')",
                Long.class, BusinessLineSaveRequest.class);
        assertPermission("deleteBusinessLine",
                "hasAuthority('project:business-line:delete') or hasAuthority('project:business-line:manage')", Long.class);
    }

    @Test
    void listBusinessLines_passesKeywordAndPages() throws Exception {
        when(service.listBusinessLines("保险")).thenReturn(List.of(line(1L, "BL000013"), line(2L, "BL000001"), line(3L, "BL000003")));

        mockMvc.perform(get("/api/projects/business-lines").param("keyword", "保险").param("page", "2").param("pageSize", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].businessLineCode").value("BL000003"));

        verify(service, times(1)).listBusinessLines("保险");
    }

    @Test
    void listBusinessLines_returnsTheWholeBusinessLine() throws Exception {
        when(service.listBusinessLines("保险")).thenReturn(List.of(line(1L, "BL000013")));

        mockMvc.perform(get("/api/projects/business-lines").param("keyword", "保险"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].businessLineName").value("业务线1"))
                .andExpect(jsonPath("$.data.items[0].supportedEnvironments[0]").value("DEV"))
                .andExpect(jsonPath("$.data.items[0].accessConfigs[0].endpointUrl").value("http://ops.example.test"))
                .andExpect(jsonPath("$.data.items[0].accessConfigs[0].loginUsername").value("reader"));
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = ProjectController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }

    private static BusinessLineResponse line(Long id, String code) {
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 0, 0);
        BusinessLineAccessConfigResponse accessConfig = new BusinessLineAccessConfigResponse(id, "PROD", "OPERATIONS", "运营后台",
                "http://ops.example.test", "/", "reader", false, 1, true, at, at);
        return new BusinessLineResponse(id, code, "业务线" + id, "group-" + id, "说明", true, List.of("DEV", "PROD"),
                List.of(accessConfig), at, at);
    }
}
