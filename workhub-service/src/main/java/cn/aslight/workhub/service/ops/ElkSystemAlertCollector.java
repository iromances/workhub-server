package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.SystemAlertScopeIngestionMapper;
import cn.aslight.workhub.model.ops.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 系统预警采集。类名、任务编码沿用历史命名；自 REQ-ac608c0d 起按范围自己的来源类型选读取实现，ELK 与华为云 LTS 并存。
 * 是否启用、回看多久、超时多长都取自该范围来源的运行参数。
 */
@Service
public class ElkSystemAlertCollector {
    private static final Logger log=LoggerFactory.getLogger(ElkSystemAlertCollector.class);
    private final AtomicBoolean running=new AtomicBoolean();
    private final LogSourceRouter logSources;
    private final SystemAlertScopeIngestionMapper ingestionMapper;
    private final SystemAlertCollectionStore store;

    public ElkSystemAlertCollector(LogSourceRouter logSources,SystemAlertScopeIngestionMapper ingestionMapper,
            SystemAlertCollectionStore store) {
        this.logSources=logSources; this.ingestionMapper=ingestionMapper; this.store=store;
    }
    public void collect() { collect(false); }
    public void resume() { collect(true); }
    private void collect(boolean pendingOnly) {
        if(!running.compareAndSet(false,true)) return;
        try {
            var pending=pendingOnly?new HashSet<>(store.pending()):Set.<Long>of();
            if(pendingOnly && pending.isEmpty()) return;
            var scopes=ingestionMapper.findEnabledScopes().stream().filter(scope->!pendingOnly || pending.contains(scope.getId())).toList();
            attachScopeChildren(scopes);
            var rules=ingestionMapper.findEnabledRules(); attachRuleKeywords(rules);
            for(var scope:scopes) collectScope(scope,rules);
        } catch(Exception ex) { log.warn("ELK采集调度失败，原因={}",safeError(ex)); }
        finally { running.set(false); }
    }
    private void collectScope(SystemAlertScopeEntity scope,List<SystemAlertRuleEntity> rules) {
        SystemAlertCollectionStore.Claim claim=null;
        try {
            // 各范围的来源各自决定是否启用、回看多久、超时多长。来源未启用时静默跳过，与原来 ELK 未启用时一致；
            // 来源配置整体不可用时只记一条告警，不逐个范围写失败状态，也与原来一致。
            var source=logSources.source(scope);
            var runtime=source.runtime(scope);
            if(!runtime.enabled()) return;
            claim=store.claim(scope,rules,runtime.lookbackMinutes(),runtime.requestTimeoutSeconds());
            if(claim==null) return;
            var fixed=claim.definition().scope(); var state=claim.state();
            var page=source.readErrorPage(fixed.targetExpression(),SystemAlertCollectionStore.selected(fixed),fixed.getEnvironmentCode(),
                    state.fromTime().toInstant(ZoneOffset.UTC),SystemAlertCollectionStore.readTo(state).toInstant(ZoneOffset.UTC),store.position(state));
            store.commit(claim,page);
        } catch(Exception ex) {
            String message=safeError(ex);
            try {
                if(claim!=null) store.fail(claim,message,ex instanceof SystemAlertLogSource.RestartRequired);
                else ingestionMapper.saveFailure(scope.getId(),message);
            } catch(Exception stateError) { log.warn("保存ELK采集失败状态失败，scopeId={}，原因={}",scope.getId(),stateError.getClass().getSimpleName()); }
            log.warn("ELK系统预警采集未完成，scopeId={}，原因={}",scope.getId(),message);
        }
    }

    private void attachScopeChildren(List<SystemAlertScopeEntity> scopes) {
        if (scopes.isEmpty()) {
            return;
        }
        List<Long> ids = scopes.stream().map(SystemAlertScopeEntity::getId).toList();
        Map<Long, List<SystemAlertScopeServiceEntity>> servicesByScope = ingestionMapper.findServices(ids).stream()
                .collect(Collectors.groupingBy(SystemAlertScopeServiceEntity::scopeId));
        Map<Long, List<String>> patternsByScope = ingestionMapper.findIndexPatterns(ids).stream()
                .collect(Collectors.groupingBy(
                        SystemAlertScopeIndexEntity::scopeId,
                        Collectors.mapping(SystemAlertScopeIndexEntity::indexPattern, Collectors.toList())
                ));
        Map<Long, List<SystemAlertScopeStreamEntity>> streamsByScope = ingestionMapper.findStreams(ids).stream()
                .collect(Collectors.groupingBy(SystemAlertScopeStreamEntity::scopeId));
        for (SystemAlertScopeEntity scope : scopes) {
            scope.setServices(servicesByScope.getOrDefault(scope.getId(), List.of()));
            List<String> patterns = patternsByScope.getOrDefault(scope.getId(), List.of());
            scope.setIndexPatterns(patterns);
            scope.setIndexPatternExpression(patterns.isEmpty() ? null : String.join(",", patterns));
            scope.setLogStreams(streamsByScope.getOrDefault(scope.getId(), List.of()));
        }
    }

    private void attachRuleKeywords(List<SystemAlertRuleEntity> rules) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        List<Long> ids = rules.stream().map(SystemAlertRuleEntity::getId).toList();
        Map<Long, List<String>> keywordsByRule = ingestionMapper.findRuleKeywords(ids).stream()
                .collect(Collectors.groupingBy(
                        SystemAlertRuleKeywordEntity::ruleId,
                        Collectors.mapping(SystemAlertRuleKeywordEntity::keyword, Collectors.toList())
                ));
        for (SystemAlertRuleEntity rule : rules) {
            rule.setKeywords(keywordsByRule.getOrDefault(rule.getId(), List.of()));
        }
    }

    private String safeError(Exception ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            message = ex.getClass().getSimpleName();
        }
        // 密钥类的“名=值”一律打码；限定词首边界，免得把 task、risk 这类词里的 sk 也当成密钥名（REQ-ac608c0d 补了 AK/SK）。
        return abbreviate(message.replaceAll("(?i)\\b((api)?key|authorization|password|passwd|token|secret|ak|sk|signature)\\s*[:=]\\s*\\S+", "$1=***"), 1_000);
    }

    private String abbreviate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) return value;
        return value.substring(0, maxLength);
    }
}
