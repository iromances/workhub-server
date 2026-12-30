package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.model.mcp.McpK8sClusterConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sClusterResponse;
import cn.aslight.workhub.model.mcp.McpK8sConnectionTestResponse;
import cn.aslight.workhub.model.mcp.McpK8sProfile;
import cn.aslight.workhub.model.mcp.McpK8sTargetConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sTargetResponse;
import cn.aslight.workhub.service.mcp.McpK8sService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpK8sControllerTest {

    @Test
    void testClusterConnection_shouldExposeRouteAndSafeResult() throws Exception {
        McpK8sService k8sService = mock(McpK8sService.class);
        when(k8sService.testClusterConnection(any(McpK8sClusterConnectionTestRequest.class), isNull(), any()))
                .thenReturn(new McpK8sConnectionTestResponse(true, 38L, "连接成功",
                        List.of("集群版本 v1.28.9"), LocalDateTime.of(2026, 12, 25, 9, 0)));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new McpK8sController(k8sService)).build();

        mockMvc.perform(post("/api/mcp/k8s/clusters/test-connection")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "apiBaseUrl": "https://rancher.example.com/k8s/clusters/c-1",
                                  "token": "plain-read-only-token"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.durationMs").value(38))
                .andExpect(jsonPath("$.data.message").value("连接成功"))
                .andExpect(jsonPath("$.data.observations[0]").value("集群版本 v1.28.9"))
                .andExpect(jsonPath("$.data.token").doesNotExist());
    }

    @Test
    void testTargetConnection_shouldExposeRouteAndSafeResult() throws Exception {
        McpK8sService k8sService = mock(McpK8sService.class);
        when(k8sService.testTargetConnection(any(McpK8sTargetConnectionTestRequest.class), isNull(), any()))
                .thenReturn(new McpK8sConnectionTestResponse(false, 65L,
                        "命名空间可读，但找不到工作负载：ol-order-api", List.of(), LocalDateTime.of(2026, 12, 25, 9, 0)));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new McpK8sController(k8sService)).build();

        mockMvc.perform(post("/api/mcp/k8s/targets/test-connection")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetId": 21
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.message").value("命名空间可读，但找不到工作负载：ol-order-api"));
    }

    @Test
    void listTargets_shouldReturnPageWithProfilesButNoClusterToken() throws Exception {
        McpK8sService k8sService = mock(McpK8sService.class);
        when(k8sService.listTargets("BL000005", "test", false)).thenReturn(List.of(new McpK8sTargetResponse(
                21L, "bl000005-test-k8s-test-ol", 7L, "测试集群", "设备测试目标",
                List.of("BL000005"), List.of("智能柜（BL000005）"), "TEST", "test-ol",
                List.of("ol-gateway"), List.of(new McpK8sProfile("diagnostic", 200, 10, 65536, 50)),
                true, null, null, null)));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new McpK8sController(k8sService)).build();

        mockMvc.perform(get("/api/mcp/k8s/targets")
                        .param("businessLineCode", "BL000005")
                        .param("environmentCode", "test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].targetKey").value("bl000005-test-k8s-test-ol"))
                .andExpect(jsonPath("$.data.items[0].clusterName").value("测试集群"))
                .andExpect(jsonPath("$.data.items[0].namespace").value("test-ol"))
                .andExpect(jsonPath("$.data.items[0].workloads[0]").value("ol-gateway"))
                .andExpect(jsonPath("$.data.items[0].profiles[0].maxLines").value(200))
                .andExpect(jsonPath("$.data.items[0].token").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].tokenEncrypted").doesNotExist());
    }

    @Test
    void listClusters_shouldExposeRoute() throws Exception {
        McpK8sService k8sService = mock(McpK8sService.class);
        when(k8sService.listClusters()).thenReturn(List.of(new McpK8sClusterResponse(
                7L, "测试集群", "https://rancher.example.com/k8s/clusters/c-1", true, true, true, 2, null, null, null)));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new McpK8sController(k8sService)).build();

        mockMvc.perform(get("/api/mcp/k8s/clusters"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].name").value("测试集群"))
                .andExpect(jsonPath("$.data.items[0].tokenConfigured").value(true))
                .andExpect(jsonPath("$.data.items[0].tokenEncrypted").doesNotExist());
    }

    @Test
    void mutations_shouldDenyViewOnlyCallers() {
        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var controller = context.getBean(McpK8sController.class);
            var k8sService = context.getBean(McpK8sService.class);
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("lisi", "pw", "ops:mcp-resource:view"));

            assertThrows(AccessDeniedException.class, () -> controller.createCluster(null, null, null));
            assertThrows(AccessDeniedException.class, () -> controller.updateCluster(7L, null, null, null));
            assertThrows(AccessDeniedException.class, () -> controller.deleteCluster(7L, null, null));
            assertThrows(AccessDeniedException.class, () -> controller.createTarget(null, null, null));
            assertThrows(AccessDeniedException.class, () -> controller.updateTarget(21L, null, null, null));
            assertThrows(AccessDeniedException.class, () -> controller.deleteTarget(21L, null, null));
            // 已保存目标的探测走修改权限：它会用保存的令牌访问集群
            assertThrows(AccessDeniedException.class, () -> controller.testTargetConnection(null, null, null));
            verifyNoInteractions(k8sService);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void connectionTestOfUnsavedCluster_shouldRequireCreatePermission() {
        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var controller = context.getBean(McpK8sController.class);
            var k8sService = context.getBean(McpK8sService.class);
            McpK8sClusterConnectionTestRequest request = new McpK8sClusterConnectionTestRequest();
            request.setApiBaseUrl("https://rancher.example.com");
            request.setToken("token");
            when(k8sService.testClusterConnection(any(), isNull(), isNull()))
                    .thenReturn(new McpK8sConnectionTestResponse(true, 1L, "连接成功", List.of(), LocalDateTime.now()));

            // 只有查看权限：新建集群的探测被拒
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("wangwu", "pw", "ops:mcp-resource:view"));
            assertThrows(AccessDeniedException.class, () -> controller.testClusterConnection(request, null, null));
            verifyNoInteractions(k8sService);

            // 修改权限可以测试已保存的集群（id 非空），但不能拿它新建
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("zhaoliu", "pw", "ops:mcp-resource:update"));
            assertThrows(AccessDeniedException.class, () -> controller.testClusterConnection(request, null, null));
            request.setId(7L);
            controller.testClusterConnection(request, null, null);
            verify(k8sService).testClusterConnection(request, null, null);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean
        McpK8sService mcpK8sService() {
            return mock(McpK8sService.class);
        }

        @Bean
        McpK8sController mcpK8sController(McpK8sService k8sService) {
            return new McpK8sController(k8sService);
        }
    }
}
