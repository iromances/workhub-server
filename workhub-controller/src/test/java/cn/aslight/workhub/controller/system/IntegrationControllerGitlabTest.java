package cn.aslight.workhub.controller.system;

import cn.aslight.workhub.model.system.IntegrationConfigSaveRequest;
import cn.aslight.workhub.service.system.IntegrationApiCatalogService;
import cn.aslight.workhub.service.system.IntegrationCatalogService;
import cn.aslight.workhub.service.system.IntegrationConfigService;
import cn.aslight.workhub.service.system.IntegrationProbeService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class IntegrationControllerGitlabTest {
    @Test
    void viewingDoesNotGrantProbeOrSaveAndGenericManagersCannotBypassIntegrationPermissions() {
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var controller = context.getBean(IntegrationController.class);
            var request = new IntegrationConfigSaveRequest();
            request.setGitlab(new IntegrationConfigSaveRequest.GitlabSave("https://git.example", null, "master", null));
            var reader = new TestingAuthenticationToken("viewer", "", "system:integration:view", "system:config:manage");
            SecurityContextHolder.getContext().setAuthentication(reader);
            controller.config(7L);
            assertThrows(AccessDeniedException.class, () -> controller.saveConfig(7L, request, reader, null));
            assertThrows(AccessDeniedException.class, () -> controller.probe(7L));
            var editor = new TestingAuthenticationToken("editor", "", "system:integration:update");
            SecurityContextHolder.getContext().setAuthentication(editor);
            controller.saveConfig(7L, request, editor, null);
            controller.probe(7L);
            var configs = context.getBean(IntegrationConfigService.class);
            verify(configs).get(7L);
            verify(configs).save(7L, request, "editor", null);
            verify(context.getBean(IntegrationProbeService.class)).probe(null);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class Config {
        @Bean IntegrationConfigService configs() { return mock(IntegrationConfigService.class); }
        @Bean IntegrationProbeService probe() { return mock(IntegrationProbeService.class); }
        @Bean IntegrationController controller(IntegrationConfigService configs, IntegrationProbeService probe) {
            return new IntegrationController(mock(IntegrationCatalogService.class), probe, configs, mock(IntegrationApiCatalogService.class));
        }
    }
}
