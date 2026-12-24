package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.SystemAlertScopeMapper;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeIndexEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeSaveRequest;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceRequest;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemAlertScopeServiceTest {

    @Test
    void allModeShouldAllowEmptyServiceList() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        SystemAlertScopeSaveRequest request = request("ALL");

        var response = service.create(request);

        assertEquals("ALL", response.watchMode());
        assertEquals(List.of(), response.services());
        assertEquals(List.of("amp-*", "amp-history-*"), response.indexPatterns());
        // 不传来源就是 ELK，与存量范围一致（REQ-ac608c0d）。
        assertEquals("ELK", response.sourceType());
        assertEquals(List.of(), response.logStreams());
    }

    @Test
    void selectedModeShouldRequireEnabledService() {
        SystemAlertScopeService service = new SystemAlertScopeService(new FakeMapper());
        SystemAlertScopeSaveRequest request = request("SELECTED");
        SystemAlertScopeServiceRequest disabled = new SystemAlertScopeServiceRequest();
        disabled.setSubsystemName("资产支付");
        disabled.setServiceName("asset-payment");
        disabled.setEnabled(false);
        request.setServices(List.of(disabled));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.create(request));

        assertEquals("指定子系统模式下至少配置一个启用子系统", error.getMessage());
    }

    @Test
    void updateShouldReplaceChildrenAndResetCursor() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        service.create(request("ALL"));
        SystemAlertScopeSaveRequest update = request("SELECTED");
        SystemAlertScopeServiceRequest selected = new SystemAlertScopeServiceRequest();
        selected.setSubsystemName("资产支付");
        selected.setServiceName("asset-payment");
        selected.setEnabled(true);
        update.setServices(List.of(selected));

        var response = service.update(7L, update);

        assertEquals("SELECTED", response.watchMode());
        assertEquals(List.of("asset-payment"), response.services().stream()
                .map(item -> item.serviceName()).toList());
        assertEquals(1, mapper.syncStateDeleteCount);
    }

    // ---- REQ-ac608c0d 日志来源 ----

    @Test
    void elkScopeStillNeedsAnIndexPatternWhenCreated() {
        SystemAlertScopeService service = new SystemAlertScopeService(new FakeMapper());
        SystemAlertScopeSaveRequest request = request("ALL");
        request.setIndexPatterns(List.of());

        assertEquals("至少配置一个日志索引模式",
                assertThrows(IllegalArgumentException.class, () -> service.create(request)).getMessage());
    }

    @Test
    void ltsScopeNeedsAStreamAndDoesNotNeedIndexPatterns() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        SystemAlertScopeSaveRequest request = ltsRequest();

        var response = service.create(request);

        assertEquals("LTS", response.sourceType());
        assertEquals(List.of(), response.indexPatterns());
        assertEquals(List.of("group-1/stream-a", "group-1/stream-b"),
                response.logStreams().stream().map(item -> item.logGroupId() + "/" + item.logStreamId()).toList());
        assertEquals("LTS", mapper.stored.getSourceType());

        SystemAlertScopeSaveRequest noStream = ltsRequest();
        noStream.setLogStreams(null);
        assertEquals("日志来源为华为云 LTS 时至少配置一个日志流",
                assertThrows(IllegalArgumentException.class, () -> service.create(noStream)).getMessage());

        SystemAlertScopeSaveRequest unknown = request("ALL");
        unknown.setSourceType("KIBANA");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.create(unknown))
                .getMessage().contains("不支持的日志来源"));
    }

    @Test
    void streamIdsAreValidatedAndDuplicatesRejected() {
        SystemAlertScopeService service = new SystemAlertScopeService(new FakeMapper());

        SystemAlertScopeSaveRequest bad = ltsRequest();
        bad.setLogStreams(List.of(stream("group/1", "stream-a")));
        assertEquals("日志组ID非法：group/1",
                assertThrows(IllegalArgumentException.class, () -> service.create(bad)).getMessage());

        SystemAlertScopeSaveRequest duplicated = ltsRequest();
        duplicated.setLogStreams(List.of(stream("group-1", "stream-a"), stream("group-1", "stream-a")));
        assertEquals("日志流重复：group-1/stream-a",
                assertThrows(IllegalArgumentException.class, () -> service.create(duplicated)).getMessage());

        SystemAlertScopeSaveRequest tooMany = ltsRequest();
        tooMany.setLogStreams(java.util.stream.IntStream.rangeClosed(1, 21)
                .mapToObj(index -> stream("group-1", "stream-" + index)).toList());
        assertEquals("日志流最多配置20个",
                assertThrows(IllegalArgumentException.class, () -> service.create(tooMany)).getMessage());
    }

    @Test
    void ltsReadSequencesAreCappedAtStreamsTimesEnabledServices() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        SystemAlertScopeSaveRequest request = ltsRequest();
        request.setWatchMode("SELECTED");
        request.setServices(List.of(selected("asset-payment"), selected("asset-settlement"), selected("asset-ledger")));
        request.setLogStreams(List.of(stream("group-1", "stream-a"), stream("group-1", "stream-b")));
        // 2 条日志流 × 3 个启用服务 = 6 个读取序列，没超。
        assertEquals(2, service.create(request).logStreams().size());

        SystemAlertScopeSaveRequest over = ltsRequest();
        over.setWatchMode("SELECTED");
        over.setServices(java.util.stream.IntStream.rangeClosed(1, 11)
                .mapToObj(index -> selected("asset-" + index)).toList());
        over.setLogStreams(java.util.stream.IntStream.rangeClosed(1, 20)
                .mapToObj(index -> stream("group-1", "stream-" + index)).toList());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.create(over));
        assertTrue(error.getMessage().contains("最多200个，当前220个"), error.getMessage());
        // 校验在建范围之前，不会留下半个范围。
        assertEquals(1, mapper.created);
    }

    @Test
    void switchingSourceBackAndForthKeepsBothConfigurations() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        service.create(request("ALL"));

        // ELK → LTS：索引模式不带也没关系，原来那套留着。
        var switched = service.update(7L, ltsRequest());
        assertEquals("LTS", switched.sourceType());
        assertEquals(List.of("amp-*", "amp-history-*"), switched.indexPatterns());
        assertEquals(2, switched.logStreams().size());

        // 旧版前端编辑 LTS 范围：既不传来源也不传日志流，来源和日志流都保持原样，只改它带的字段。
        SystemAlertScopeSaveRequest legacyEdit = request("ALL");
        legacyEdit.setRemark("旧版前端改备注");
        legacyEdit.setIndexPatterns(List.of("amp-*"));
        var kept = service.update(7L, legacyEdit);
        assertEquals("LTS", kept.sourceType());
        assertEquals(2, kept.logStreams().size());
        assertEquals("旧版前端改备注", kept.remark());
        assertEquals(List.of("amp-*"), kept.indexPatterns());

        // LTS → ELK：不带日志流，日志流留着；索引模式按这次提交的替换。
        SystemAlertScopeSaveRequest back = request("ALL");
        back.setSourceType("ELK");
        back.setIndexPatterns(List.of("amp-new-*"));
        var restored = service.update(7L, back);
        assertEquals("ELK", restored.sourceType());
        assertEquals(List.of("amp-new-*"), restored.indexPatterns());
        assertEquals(2, restored.logStreams().size());

        // 换一种来源后采集游标清掉，下一轮按新的读取目标重新开始。
        assertEquals(3, mapper.syncStateDeleteCount);
    }

    @Test
    void switchingToElkWithoutAnyIndexPatternIsRejected() {
        FakeMapper mapper = new FakeMapper();
        SystemAlertScopeService service = new SystemAlertScopeService(mapper);
        service.create(ltsRequest());

        SystemAlertScopeSaveRequest back = request("ALL");
        back.setSourceType("ELK");
        back.setIndexPatterns(List.of());
        assertEquals("至少配置一个日志索引模式",
                assertThrows(IllegalArgumentException.class, () -> service.update(7L, back)).getMessage());

        // 删范围时日志流一起删。
        service.delete(7L);
        assertTrue(mapper.streams.isEmpty());
        assertTrue(service.list(null, null, false).isEmpty());
    }

    private SystemAlertScopeSaveRequest ltsRequest() {
        SystemAlertScopeSaveRequest request = request("ALL");
        request.setSourceType("LTS");
        request.setIndexPatterns(null);
        request.setLogStreams(List.of(stream("group-1", "stream-a"), stream("group-1", "stream-b")));
        return request;
    }

    private SystemAlertScopeStreamRequest stream(String groupId, String streamId) {
        SystemAlertScopeStreamRequest stream = new SystemAlertScopeStreamRequest();
        stream.setLogGroupId(groupId);
        stream.setLogStreamId(streamId);
        return stream;
    }

    private SystemAlertScopeServiceRequest selected(String name) {
        SystemAlertScopeServiceRequest service = new SystemAlertScopeServiceRequest();
        service.setSubsystemName("资产支付");
        service.setServiceName(name);
        service.setEnabled(true);
        return service;
    }

    private SystemAlertScopeSaveRequest request(String mode) {
        SystemAlertScopeSaveRequest request = new SystemAlertScopeSaveRequest();
        request.setBusinessLineCode("BL000001");
        request.setEnvironmentCode("prod");
        request.setWatchMode(mode);
        request.setIndexPatterns(List.of("amp-*", "amp-history-*", "amp-*"));
        request.setEnabled(true);
        return request;
    }

    private static class FakeMapper implements SystemAlertScopeMapper {
        private SystemAlertScopeEntity stored;
        private final List<SystemAlertScopeServiceEntity> services = new ArrayList<>();
        private final List<SystemAlertScopeIndexEntity> indexes = new ArrayList<>();
        private final List<SystemAlertScopeStreamEntity> streams = new ArrayList<>();
        private int syncStateDeleteCount;
        private int created;

        @Override public List<SystemAlertScopeEntity> findScopes(String businessLineCode, String environmentCode,
                                                                 boolean enabledOnly) {
            return stored == null ? List.of() : List.of(stored);
        }
        @Override public SystemAlertScopeEntity findById(Long id) {
            return stored != null && id.equals(stored.getId()) ? stored : null;
        }
        @Override public SystemAlertScopeEntity findByIdentity(String businessLineCode, String environmentCode) {
            if (stored == null) return null;
            return stored.getBusinessLineCode().equals(businessLineCode)
                    && stored.getEnvironmentCode().equals(environmentCode) ? stored : null;
        }
        @Override public List<SystemAlertScopeServiceEntity> findServices(List<Long> scopeIds) {
            return services.stream().filter(item -> scopeIds.contains(item.scopeId())).toList();
        }
        @Override public List<SystemAlertScopeIndexEntity> findIndexPatterns(List<Long> scopeIds) {
            return indexes.stream().filter(item -> scopeIds.contains(item.scopeId())).toList();
        }
        @Override public List<SystemAlertScopeStreamEntity> findStreams(List<Long> scopeIds) {
            return streams.stream().filter(item -> scopeIds.contains(item.scopeId())).toList();
        }
        @Override public int insertScope(SystemAlertScopeEntity entity) {
            entity.setId(7L);
            stored = entity;
            created++;
            return 1;
        }
        @Override public int updateScope(SystemAlertScopeEntity entity) {
            // 只更新列：子表不走这条 SQL，由服务另行替换。
            SystemAlertScopeEntity merged = new SystemAlertScopeEntity();
            merged.setId(stored.getId());
            merged.setBusinessLineCode(entity.getBusinessLineCode());
            merged.setEnvironmentCode(entity.getEnvironmentCode());
            merged.setWatchMode(entity.getWatchMode());
            merged.setSourceType(entity.getSourceType());
            merged.setEnabled(entity.getEnabled());
            merged.setRemark(entity.getRemark());
            stored = merged;
            return 1;
        }
        @Override public int insertService(SystemAlertScopeServiceEntity entity) {
            services.add(new SystemAlertScopeServiceEntity(
                    (long) services.size() + 1, entity.scopeId(), entity.subsystemName(),
                    entity.serviceName(), entity.enabled(), entity.sortOrder()));
            return 1;
        }
        @Override public int insertIndexPattern(SystemAlertScopeIndexEntity entity) {
            indexes.add(new SystemAlertScopeIndexEntity(
                    (long) indexes.size() + 1, entity.scopeId(), entity.indexPattern(), entity.sortOrder()));
            return 1;
        }
        @Override public int insertStream(SystemAlertScopeStreamEntity entity) {
            streams.add(new SystemAlertScopeStreamEntity(
                    (long) streams.size() + 1, entity.scopeId(), entity.logGroupId(), entity.logStreamId(), entity.sortOrder()));
            return 1;
        }
        @Override public int deleteServices(Long scopeId) {
            services.removeIf(item -> scopeId.equals(item.scopeId()));
            return 1;
        }
        @Override public int deleteIndexPatterns(Long scopeId) {
            indexes.removeIf(item -> scopeId.equals(item.scopeId()));
            return 1;
        }
        @Override public int deleteStreams(Long scopeId) {
            streams.removeIf(item -> scopeId.equals(item.scopeId()));
            return 1;
        }
        @Override public int deleteSyncState(Long scopeId) {
            syncStateDeleteCount++;
            return 1;
        }
        @Override public int deleteScope(Long id) {
            stored = null;
            return 1;
        }
    }
}
