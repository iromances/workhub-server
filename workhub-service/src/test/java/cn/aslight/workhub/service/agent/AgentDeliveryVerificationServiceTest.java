package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentDeliveryVerificationServiceTest {
    @Test
    void checksScopeBeforeReadingConnectionAndVerifiesOnlyTheDeclaredCommit() {
        var mapper = mock(AgentMapper.class);
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("turn");
        when(mapper.listActiveRunAgentIds()).thenReturn(List.of("agent"));
        when(mapper.listActiveRunsByAgent("agent")).thenReturn(List.of(run));
        var scope = new AgentScope("BL000001", "TEST");
        var context = new AgentToolContext("turn", "agent", "tester", null, new AgentRunSpec("", List.of(scope)));
        var store = mock(AgentRunStore.class);
        when(store.toolContext("turn")).thenReturn(context);
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setGitlabGroupName("group");
        when(lines.findByCode("BL000001")).thenReturn(line);
        var access = mock(AgentAccessService.class);
        var configs = mock(SysConfigService.class);
        var gitlab = mock(AgentGitLabClient.class);
        var service = new AgentDeliveryVerificationService(mapper, store, access, lines, configs, gitlab,
                new ObjectMapper(), mock(TransactionTemplate.class));
        var sha = "a".repeat(40);
        String branch = "feature/one";
        assertThrows(IllegalArgumentException.class, () -> service.submitForChatTurn("other/repo", branch, sha, null));
        verifyNoInteractions(configs, gitlab);
        String project = "group/repo";
        URI base = URI.create("https://git.example");
        when(configs.findPlainValues("gitlab.global")).thenReturn(Map.of("webApiUrl", base.toString(), "accessToken", "fixture"));
        var target = new AgentGitLabClient.Target(base, 1, project, "fixture");
        when(gitlab.resolve(base, project, "fixture")).thenReturn(target);
        when(gitlab.branch(target, branch)).thenReturn(new AgentGitLabClient.Branch(branch, sha, false, false));
        var result = service.submitForChatTurn(project, branch, sha, null);
        assertEquals("VERIFIED", result.get("status"));
        assertFalse(result.toString().contains("fixture"));
        verify(access).requireScope(context, scope);
        verify(configs).findPlainValues("gitlab.global");
        assertEquals("MISMATCH", service.submitForChatTurn(project, branch, "b".repeat(40), null).get("status"));
    }
}
