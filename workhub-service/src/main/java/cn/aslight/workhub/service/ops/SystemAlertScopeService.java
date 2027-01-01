package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.SystemAlertScopeMapper;
import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeIndexEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeSaveRequest;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceRequest;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamEntity;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamRequest;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamResponse;
import cn.aslight.workhub.model.ops.SystemAlertWatchMode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class SystemAlertScopeService {

    private static final Pattern INDEX_PATTERN = Pattern.compile("[A-Za-z0-9*._-]+");
    private static final Pattern STREAM_ID_PATTERN = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final int MAX_LOG_STREAMS = 20;
    private final SystemAlertScopeMapper mapper;

    public SystemAlertScopeService(SystemAlertScopeMapper mapper) {
        this.mapper = mapper;
    }

    public List<SystemAlertScopeResponse> list(String businessLineCode, String environmentCode, boolean enabledOnly) {
        return attachChildren(mapper.findScopes(trimToNull(businessLineCode), trimToNull(environmentCode), enabledOnly))
                .stream().map(this::toResponse).toList();
    }

    @Transactional
    public SystemAlertScopeResponse create(SystemAlertScopeSaveRequest request) {
        SystemAlertScopeEntity entity = toEntity(request, SystemAlertLogSourceType.ELK, false);
        if (mapper.findByIdentity(entity.getBusinessLineCode(), entity.getEnvironmentCode()) != null) {
            throw new IllegalArgumentException("业务线关注范围已存在");
        }
        mapper.insertScope(entity);
        replaceChildren(entity);
        return toResponse(requireScope(entity.getId()));
    }

    @Transactional
    public SystemAlertScopeResponse update(Long id, SystemAlertScopeSaveRequest request) {
        SystemAlertScopeEntity existing = requireScope(id);
        // 不传来源时保持原来的来源：旧版前端编辑 LTS 范围时不会把它悄悄改回 ELK（REQ-ac608c0d）。
        SystemAlertScopeEntity entity = toEntity(request, SystemAlertLogSourceType.parse(existing.getSourceType()), true);
        // 不传的那一套沿用库里的；库里也没有时，当前来源仍然必须带齐自己的读取目标。
        if (entity.source() == SystemAlertLogSourceType.ELK
                && entity.getIndexPatterns().isEmpty() && existing.getIndexPatterns().isEmpty()) {
            throw new IllegalArgumentException("至少配置一个日志索引模式");
        }
        if (entity.source() == SystemAlertLogSourceType.LTS
                && entity.getLogStreams().isEmpty() && existing.getLogStreams().isEmpty()) {
            throw new IllegalArgumentException("日志来源为华为云 LTS 时至少配置一个日志流");
        }
        SystemAlertScopeEntity duplicate = mapper.findByIdentity(entity.getBusinessLineCode(), entity.getEnvironmentCode());
        if (duplicate != null && !duplicate.getId().equals(id)) {
            throw new IllegalArgumentException("业务线关注范围已存在");
        }
        entity.setId(id);
        mapper.updateScope(entity);
        replaceChildren(entity);
        mapper.deleteSyncState(id);
        return toResponse(requireScope(id));
    }

    @Transactional
    public void delete(Long id) {
        requireScope(id);
        mapper.deleteSyncState(id);
        mapper.deleteServices(id);
        mapper.deleteIndexPatterns(id);
        mapper.deleteStreams(id);
        if (mapper.deleteScope(id) == 0) {
            throw new IllegalArgumentException("业务线关注范围不存在");
        }
    }

    /** {@code updating} 为真时不传的那套读取目标保持库里的原样，新建时则必须带齐当前来源需要的那一套。 */
    private SystemAlertScopeEntity toEntity(SystemAlertScopeSaveRequest request, SystemAlertLogSourceType defaultSource,
                                            boolean updating) {
        SystemAlertScopeEntity entity = new SystemAlertScopeEntity();
        entity.setBusinessLineCode(requireValue(request.getBusinessLineCode(), "业务线不能为空"));
        entity.setEnvironmentCode(requireValue(request.getEnvironmentCode(), "环境不能为空").toUpperCase(Locale.ROOT));
        SystemAlertWatchMode mode = SystemAlertWatchMode.parse(request.getWatchMode());
        SystemAlertLogSourceType source = request.getSourceType() == null || request.getSourceType().isBlank()
                ? defaultSource : SystemAlertLogSourceType.parse(request.getSourceType());
        entity.setWatchMode(mode.name());
        entity.setSourceType(source.name());
        entity.setEnabled(request.getEnabled() == null || request.getEnabled());
        entity.setRemark(trimToNull(request.getRemark()));
        entity.setServices(normalizeServices(request.getServices()));
        entity.setIndexPatterns(normalizeIndexPatterns(request.getIndexPatterns(), source, updating));
        entity.setLogStreams(normalizeLogStreams(request.getLogStreams(), source, mode,
                entity.getServices().stream().filter(item -> Boolean.TRUE.equals(item.enabled())).count(), updating));
        if (mode == SystemAlertWatchMode.SELECTED
                && entity.getServices().stream().noneMatch(item -> Boolean.TRUE.equals(item.enabled()))) {
            throw new IllegalArgumentException("指定子系统模式下至少配置一个启用子系统");
        }
        return entity;
    }

    private List<SystemAlertScopeServiceEntity> normalizeServices(List<SystemAlertScopeServiceRequest> requests) {
        LinkedHashMap<String, SystemAlertScopeServiceEntity> normalized = new LinkedHashMap<>();
        if (requests == null) {
            return List.of();
        }
        int order = 0;
        for (SystemAlertScopeServiceRequest request : requests) {
            if (request == null) {
                throw new IllegalArgumentException("关注子系统不能为空");
            }
            String serviceName = requireValue(request.getServiceName(), "服务名不能为空");
            String identity = serviceName.toLowerCase(Locale.ROOT);
            if (normalized.containsKey(identity)) {
                throw new IllegalArgumentException("关注子系统服务名重复：" + serviceName);
            }
            normalized.put(identity, new SystemAlertScopeServiceEntity(
                    null, null,
                    requireValue(request.getSubsystemName(), "子系统名称不能为空"),
                    serviceName, request.getEnabled() == null || request.getEnabled(), order++));
        }
        return List.copyOf(normalized.values());
    }

    /** ELK 来源新建时至少一个索引模式；LTS 来源可以不带索引模式（日志在日志流里，不按索引找）。 */
    private List<String> normalizeIndexPatterns(List<String> values, SystemAlertLogSourceType source, boolean updating) {
        if (values == null || values.isEmpty()) {
            if (source == SystemAlertLogSourceType.LTS || updating) {
                return List.of();
            }
            throw new IllegalArgumentException("至少配置一个日志索引模式");
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            String pattern = requireValue(value, "日志索引模式不能为空");
            if (pattern.length() > 255 || !INDEX_PATTERN.matcher(pattern).matches()) {
                throw new IllegalArgumentException("日志索引模式非法：" + pattern);
            }
            normalized.add(pattern);
        }
        if (normalized.size() > 20) {
            throw new IllegalArgumentException("日志索引模式最多配置20个");
        }
        return List.copyOf(normalized);
    }

    /** LTS 来源新建时至少一个日志流；非 LTS 来源下传了也保存，但不参与读取。 */
    private List<SystemAlertScopeStreamEntity> normalizeLogStreams(List<SystemAlertScopeStreamRequest> requests,
                                                                    SystemAlertLogSourceType source,
                                                                    SystemAlertWatchMode mode,
                                                                    long enabledServices,
                                                                    boolean updating) {
        if (requests == null || requests.isEmpty()) {
            if (source == SystemAlertLogSourceType.LTS && !updating) {
                throw new IllegalArgumentException("日志来源为华为云 LTS 时至少配置一个日志流");
            }
            return List.of();
        }
        LinkedHashMap<String, SystemAlertScopeStreamEntity> normalized = new LinkedHashMap<>();
        int order = 0;
        for (SystemAlertScopeStreamRequest request : requests) {
            if (request == null) {
                throw new IllegalArgumentException("日志流不能为空");
            }
            String groupId = requireValue(request.getLogGroupId(), "日志组ID不能为空");
            String streamId = requireValue(request.getLogStreamId(), "日志流ID不能为空");
            if (!STREAM_ID_PATTERN.matcher(groupId).matches()) {
                throw new IllegalArgumentException("日志组ID非法：" + groupId);
            }
            if (!STREAM_ID_PATTERN.matcher(streamId).matches()) {
                throw new IllegalArgumentException("日志流ID非法：" + streamId);
            }
            if (normalized.putIfAbsent(groupId + "/" + streamId,
                    new SystemAlertScopeStreamEntity(null, null, groupId, streamId, order)) != null) {
                throw new IllegalArgumentException("日志流重复：" + groupId + "/" + streamId);
            }
            order++;
        }
        if (normalized.size() > MAX_LOG_STREAMS) {
            throw new IllegalArgumentException("日志流最多配置" + MAX_LOG_STREAMS + "个");
        }
        if (source == SystemAlertLogSourceType.LTS) {
            long sequences = mode == SystemAlertWatchMode.SELECTED ? (long) normalized.size() * enabledServices : normalized.size();
            if (sequences > SystemAlertLogSourceType.MAX_SEQUENCES_PER_SCOPE) {
                throw new IllegalArgumentException("LTS 来源的读取序列（日志流数×启用的服务数）最多"
                        + SystemAlertLogSourceType.MAX_SEQUENCES_PER_SCOPE + "个，当前" + sequences + "个");
            }
        }
        return List.copyOf(normalized.values());
    }

    /**
     * 两套读取目标互不覆盖（Design 3.1）：更新时不带索引模式或日志流，库里那一套原样保留，改回另一种来源时配置还在；
     * 带了就整体替换。新建时库里没有东西，保留等于不动。
     */
    private void replaceChildren(SystemAlertScopeEntity entity) {
        Long scopeId = entity.getId();
        mapper.deleteServices(scopeId);
        for (SystemAlertScopeServiceEntity service : entity.getServices()) {
            mapper.insertService(new SystemAlertScopeServiceEntity(
                    null, scopeId, service.subsystemName(), service.serviceName(), service.enabled(), service.sortOrder()));
        }
        if (!entity.getIndexPatterns().isEmpty()) {
            mapper.deleteIndexPatterns(scopeId);
            for (int index = 0; index < entity.getIndexPatterns().size(); index++) {
                mapper.insertIndexPattern(new SystemAlertScopeIndexEntity(
                        null, scopeId, entity.getIndexPatterns().get(index), index));
            }
        }
        if (!entity.getLogStreams().isEmpty()) {
            mapper.deleteStreams(scopeId);
            for (SystemAlertScopeStreamEntity stream : entity.getLogStreams()) {
                mapper.insertStream(new SystemAlertScopeStreamEntity(
                        null, scopeId, stream.logGroupId(), stream.logStreamId(), stream.sortOrder()));
            }
        }
    }

    private SystemAlertScopeEntity requireScope(Long id) {
        SystemAlertScopeEntity scope = mapper.findById(id);
        if (scope == null) {
            throw new IllegalArgumentException("业务线关注范围不存在");
        }
        return attachChildren(List.of(scope)).getFirst();
    }

    private List<SystemAlertScopeEntity> attachChildren(List<SystemAlertScopeEntity> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }
        List<Long> ids = scopes.stream().map(SystemAlertScopeEntity::getId).toList();
        Map<Long, List<SystemAlertScopeServiceEntity>> services = mapper.findServices(ids).stream()
                .collect(Collectors.groupingBy(SystemAlertScopeServiceEntity::scopeId));
        Map<Long, List<String>> patterns = mapper.findIndexPatterns(ids).stream()
                .collect(Collectors.groupingBy(SystemAlertScopeIndexEntity::scopeId,
                        Collectors.mapping(SystemAlertScopeIndexEntity::indexPattern, Collectors.toList())));
        Map<Long, List<SystemAlertScopeStreamEntity>> streams = mapper.findStreams(ids).stream()
                .collect(Collectors.groupingBy(SystemAlertScopeStreamEntity::scopeId));
        for (SystemAlertScopeEntity scope : scopes) {
            scope.setServices(services.getOrDefault(scope.getId(), List.of()));
            scope.setIndexPatterns(patterns.getOrDefault(scope.getId(), List.of()));
            scope.setIndexPatternExpression(String.join(",", scope.getIndexPatterns()));
            scope.setLogStreams(streams.getOrDefault(scope.getId(), List.of()));
        }
        return scopes;
    }

    private SystemAlertScopeResponse toResponse(SystemAlertScopeEntity entity) {
        return new SystemAlertScopeResponse(
                entity.getId(), entity.getBusinessLineCode(), entity.getEnvironmentCode(), entity.getWatchMode(),
                entity.getServices().stream().map(item -> new SystemAlertScopeServiceResponse(
                        item.id(), item.subsystemName(), item.serviceName(), item.enabled())).toList(),
                entity.getIndexPatterns(), entity.getEnabled(), entity.getRemark(), entity.getCreatedAt(), entity.getUpdatedAt(),
                entity.getSourceType(),
                entity.getLogStreams().stream().map(item -> new SystemAlertScopeStreamResponse(
                        item.id(), item.logGroupId(), item.logStreamId())).toList());
    }

    private String requireValue(String value, String message) {
        String normalized = trimToNull(value);
        if (normalized == null) throw new IllegalArgumentException(message);
        return normalized;
    }

    private String trimToNull(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
