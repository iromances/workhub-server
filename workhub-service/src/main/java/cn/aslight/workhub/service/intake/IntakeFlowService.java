package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeFlowMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeFlowConfigResponse;
import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeApproverEntity;
import cn.aslight.workhub.model.intake.IntakeFlowSaveRequest;
import cn.aslight.workhub.model.intake.IntakeStageHandlerEntity;
import cn.aslight.workhub.model.intake.IntakeStageHandlerSaveRequest;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 立项审批流程配置（REQ-d4ba7da5，Design 3.3、3.7）：按需求类型维护节点链和阶段处理人。
 *
 * <p>节点链按版本保存。每次保存都是「停用旧版本、插入一个新版本并启用」，旧版本只停用不删除，
 * 因为在途的需求单记着它提交那一轮用的 flow_id，改配置不能动到它们，也为了查得出是谁在什么时候改的。</p>
 *
 * <p>需求单服务读启用流程只走 {@link #findEnabledFlow}，不直接读 Mapper，这样「停用后不能再提新单」只有一处判断。</p>
 */
@Service
public class IntakeFlowService {
    /** 接口路径里的类型码。业务表里存的是类型名，类型码只出现在接口上。 */
    public static final String CODE_DEVELOPMENT = "DEVELOPMENT";
    public static final String CODE_OPERATIONS = "OPERATIONS";

    private static final int MAX_NODES = 20;
    private static final int MAX_APPROVERS = 50;
    private static final int NAME_LIMIT = 64;

    private static final List<String> TYPE_CODES = List.of(CODE_DEVELOPMENT, CODE_OPERATIONS);
    private static final Set<String> APPROVE_MODES = Set.of(IntakeFlowNodeEntity.MODE_OR, IntakeFlowNodeEntity.MODE_AND);
    private static final Set<String> APPROVER_SOURCES = Set.of(IntakeFlowNodeEntity.SOURCE_FIXED,
            IntakeFlowNodeEntity.SOURCE_DEV_OWNER);
    private static final Set<String> HANDLER_ROLES = Set.of(IntakeStageHandlerEntity.ROLE_APPLICANT,
            IntakeStageHandlerEntity.ROLE_DEV_OWNER, IntakeStageHandlerEntity.ROLE_TEST_OWNER,
            IntakeStageHandlerEntity.ROLE_ANY);

    private final IntakeFlowMapper flowMapper;
    private final UserMapper userMapper;

    public IntakeFlowService(IntakeFlowMapper flowMapper, UserMapper userMapper) {
        this.flowMapper = flowMapper;
        this.userMapper = userMapper;
    }

    /** 某个需求类型当前启用的流程，提单时用。没有启用的版本时为 null。 */
    public record EnabledFlow(Long flowId, String requirementType, Integer version, List<EnabledNode> nodes) {
    }

    /**
     * 流程里的一个节点。
     * @param approvers 固定审批人的账号；审批人取「这张单的开发负责人」的节点是空列表，提单时才由需求单填进去
     */
    public record EnabledNode(Integer seq, String name, String approveMode, String approverSource, List<String> approvers) {
    }

    /** 类型码换成需求类型名；不是两个类型码之一时返回 null，由调用方决定提示语。 */
    public static String typeNameOf(String typeCode) {
        String code = trimToNull(typeCode);
        if (CODE_DEVELOPMENT.equals(code)) {
            return IntakeFlowEntity.TYPE_DEVELOPMENT;
        }
        if (CODE_OPERATIONS.equals(code)) {
            return IntakeFlowEntity.TYPE_OPERATIONS;
        }
        return null;
    }

    /** 需求类型名换成类型码；不是两种类型之一时返回 null。 */
    public static String codeOf(String requirementType) {
        if (IntakeFlowEntity.TYPE_DEVELOPMENT.equals(requirementType)) {
            return CODE_DEVELOPMENT;
        }
        if (IntakeFlowEntity.TYPE_OPERATIONS.equals(requirementType)) {
            return CODE_OPERATIONS;
        }
        return null;
    }

    /**
     * 两种需求类型各一项。flow 取最新的一个版本（含已停用的），这样页面能分清「已停用」和「从未配置」；
     * 阶段处理人和阶段动作按类型各自列出。
     */
    public List<IntakeFlowConfigResponse> listAll() {
        Map<String, String> names = displayNames();
        return TYPE_CODES.stream().map(code -> configOf(typeNameOf(code), names)).toList();
    }

    /** 固定审批人的候选：全部启用账号。只返回账号和显示名。 */
    public List<IntakeUserRef> approverOptions() {
        return userMapper.findActiveUsers().stream()
                .map(user -> new IntakeUserRef(user.userName(), displayNameOf(user)))
                .toList();
    }

    /**
     * 保存节点链：校验通过后停用旧版本，插入一个新版本并启用它。顺序即审批顺序。
     *
     * @return 该类型的最新配置
     */
    @Transactional
    public IntakeFlowConfigResponse saveNodes(String typeCode, IntakeFlowSaveRequest request, String operator) {
        String type = requireType(typeCode);
        String updatedBy = requireOperator(operator);
        // 先把整条链校验完再动库：任何一项不通过都不留下半截版本。
        List<ValidatedNode> nodes = validateNodes(request);

        flowMapper.disableEnabled(type);
        IntakeFlowEntity flow = new IntakeFlowEntity();
        flow.setRequirementType(type);
        flow.setVersion(flowMapper.findMaxVersion(type) + 1);
        flow.setEnabled(true);
        flow.setUpdatedBy(updatedBy);
        flowMapper.insert(flow);

        int seq = 0;
        for (ValidatedNode node : nodes) {
            IntakeFlowNodeEntity entity = new IntakeFlowNodeEntity();
            entity.setFlowId(flow.getId());
            entity.setSeq(++seq);
            entity.setName(node.name());
            entity.setApproveMode(node.approveMode());
            entity.setApproverSource(node.approverSource());
            flowMapper.insertNode(entity);
            // 审批人取「这张单的开发负责人」的节点不存审批人行：每一张单的开发负责人不一样。
            if (!node.approvers().isEmpty()) {
                flowMapper.insertNodeApprovers(entity.getId(), node.approvers());
            }
        }
        return configOf(type, displayNames());
    }

    /** 停用该类型的启用版本。在途的需求单用的是自己那一轮记下的版本，不受影响。没有可停用的版本时报错。 */
    @Transactional
    public IntakeFlowConfigResponse disable(String typeCode, String operator) {
        String type = requireType(typeCode);
        requireOperator(operator);
        if (flowMapper.disableEnabled(type) == 0) {
            throw new IllegalArgumentException("该需求类型尚未配置启用的审批流程");
        }
        return configOf(type, displayNames());
    }

    /**
     * 保存阶段处理人：必须不多不少覆盖该类型的全部阶段动作。整表替换（先删后插），
     * 与逐行比对相比不会漏掉被停用的旧行，且和随后的插入在同一个事务里。
     */
    @Transactional
    public IntakeFlowConfigResponse saveStageHandlers(String typeCode, IntakeStageHandlerSaveRequest request,
                                                      String operator) {
        String type = requireType(typeCode);
        String updatedBy = requireOperator(operator);
        List<String> actions = IntakeStageHandlerService.actionsOf(type);
        Map<String, String> roles = validateHandlers(request, actions);

        flowMapper.deleteStageHandlers(type);
        // 按动作清单的顺序写入，读回来的顺序就固定了。
        for (String action : actions) {
            IntakeStageHandlerEntity entity = new IntakeStageHandlerEntity();
            entity.setRequirementType(type);
            entity.setActionCode(action);
            entity.setHandlerRole(roles.get(action));
            entity.setUpdatedBy(updatedBy);
            flowMapper.insertStageHandler(entity);
        }
        return configOf(type, displayNames());
    }

    /** 该需求类型当前启用的流程及各节点审批人。没有启用的版本、或版本里没有节点时返回 null。 */
    public EnabledFlow findEnabledFlow(String requirementType) {
        IntakeFlowEntity flow = flowMapper.findEnabled(requirementType);
        if (flow == null) {
            return null;
        }
        List<IntakeFlowNodeEntity> nodes = flowMapper.findNodes(flow.getId());
        Map<Long, List<String>> approvers = approversByNode(nodes.stream().map(IntakeFlowNodeEntity::getId).toList());
        return new EnabledFlow(flow.getId(), flow.getRequirementType(), flow.getVersion(),
                nodes.stream().map(node -> new EnabledNode(node.getSeq(), node.getName(), node.getApproveMode(),
                        node.getApproverSource(), approvers.getOrDefault(node.getId(), List.of()))).toList());
    }

    /** 校验后的一个节点。approvers 已去重、去空白；DEV_OWNER 节点恒为空列表。 */
    private record ValidatedNode(String name, String approveMode, String approverSource, List<String> approvers) {
    }

    private List<ValidatedNode> validateNodes(IntakeFlowSaveRequest request) {
        if (request == null || request.nodes() == null || request.nodes().isEmpty()) {
            throw new IllegalArgumentException("至少配置一个审批节点");
        }
        if (request.nodes().size() > MAX_NODES) {
            throw new IllegalArgumentException("审批节点最多 20 个");
        }
        Set<String> activeAccounts = null;
        Set<String> names = new HashSet<>();
        int devOwnerNodes = 0;
        List<ValidatedNode> result = new ArrayList<>();
        for (IntakeFlowSaveRequest.Node node : request.nodes()) {
            String name = node == null ? null : trimToNull(node.name());
            if (name == null) {
                throw new IllegalArgumentException("节点名不能为空");
            }
            if (name.length() > NAME_LIMIT) {
                throw new IllegalArgumentException("节点名最长 64 个字符");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException("节点名「" + name + "」重复");
            }
            String approveMode = requireOption(node.approveMode(), APPROVE_MODES, "请选择审批方式",
                    "审批方式只支持或签（OR）或会签（AND）");
            String approverSource = requireOption(node.approverSource(), APPROVER_SOURCES, "请选择审批人来源",
                    "审批人来源只支持固定成员（FIXED）或这张单的开发负责人（DEV_OWNER）");
            List<String> approvers = distinct(node.approvers());
            if (IntakeFlowNodeEntity.SOURCE_DEV_OWNER.equals(approverSource)) {
                // 开发负责人只有一个人，会签没有意义；整条链也只认一个这样的节点。
                if (!IntakeFlowNodeEntity.MODE_OR.equals(approveMode)) {
                    throw new IllegalArgumentException("审批人取这张单的开发负责人的节点只能是或签");
                }
                if (++devOwnerNodes > 1) {
                    throw new IllegalArgumentException("只能有一个节点的审批人取这张单的开发负责人");
                }
                approvers = List.of();
            } else {
                if (approvers.isEmpty()) {
                    throw new IllegalArgumentException("节点「" + name + "」至少配置一个审批人");
                }
                if (approvers.size() > MAX_APPROVERS) {
                    throw new IllegalArgumentException("节点「" + name + "」的审批人最多 50 个");
                }
                // 账号表只在链里确实有固定审批人时查一次。
                if (activeAccounts == null) {
                    activeAccounts = activeAccounts();
                }
                for (String approver : approvers) {
                    if (!activeAccounts.contains(approver)) {
                        throw new IllegalArgumentException("节点「" + name + "」的审批人「" + approver + "」不是启用账号");
                    }
                }
            }
            result.add(new ValidatedNode(name, approveMode, approverSource, approvers));
        }
        return result;
    }

    /** 校验后的结果是「动作码 → 处理人角色」。缺的、多的分别报，缺的先报：动作码写错时两个都存在，先补上缺的更直观。 */
    private Map<String, String> validateHandlers(IntakeStageHandlerSaveRequest request, List<String> actions) {
        if (request == null || request.handlers() == null || request.handlers().isEmpty()) {
            throw new IllegalArgumentException("阶段处理人不能为空");
        }
        Set<String> known = new HashSet<>(actions);
        Map<String, String> roles = new LinkedHashMap<>();
        List<String> extra = new ArrayList<>();
        for (IntakeStageHandlerSaveRequest.Item item : request.handlers()) {
            String action = item == null ? null : trimToNull(item.actionCode());
            if (action == null) {
                throw new IllegalArgumentException("动作码不能为空");
            }
            if (!known.contains(action)) {
                if (!extra.contains(action)) {
                    extra.add(action);
                }
                continue;
            }
            if (roles.putIfAbsent(action, "") != null) {
                throw new IllegalArgumentException("阶段处理人里动作「" + action + "」重复");
            }
        }
        List<String> missing = actions.stream().filter(action -> !roles.containsKey(action)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("阶段处理人缺少动作：" + String.join("、", missing));
        }
        if (!extra.isEmpty()) {
            throw new IllegalArgumentException("阶段处理人含该类型没有的动作：" + String.join("、", extra));
        }
        for (IntakeStageHandlerSaveRequest.Item item : request.handlers()) {
            String role = trimToNull(item.handlerRole());
            if (role == null) {
                throw new IllegalArgumentException("请选择处理人");
            }
            if (!HANDLER_ROLES.contains(role)) {
                throw new IllegalArgumentException("处理人角色只支持 需求提出人、研发负责人、测试负责人、任何有权限的人");
            }
            String action = trimToNull(item.actionCode());
            if (known.contains(action)) {
                roles.put(action, role);
            }
        }
        return roles;
    }

    private IntakeFlowConfigResponse configOf(String type, Map<String, String> names) {
        IntakeFlowEntity flow = flowMapper.findLatest(type);
        IntakeFlowConfigResponse.Flow flowView = null;
        if (flow != null) {
            List<IntakeFlowNodeEntity> nodes = flowMapper.findNodes(flow.getId());
            Map<Long, List<String>> approvers = approversByNode(nodes.stream().map(IntakeFlowNodeEntity::getId).toList());
            flowView = new IntakeFlowConfigResponse.Flow(
                    flow.getId(),
                    flow.getVersion(),
                    Boolean.TRUE.equals(flow.getEnabled()),
                    nodes.stream().map(node -> new IntakeFlowConfigResponse.Node(
                            node.getSeq(),
                            node.getName(),
                            node.getApproveMode(),
                            node.getApproverSource(),
                            approvers.getOrDefault(node.getId(), List.of()).stream()
                                    .map(userName -> ref(userName, names)).toList())).toList(),
                    flow.getUpdatedBy(),
                    flow.getUpdatedAt());
        }
        List<IntakeFlowConfigResponse.Handler> handlers = flowMapper.findStageHandlers(type).stream()
                .map(handler -> new IntakeFlowConfigResponse.Handler(
                        handler.getActionCode(),
                        IntakeStageHandlerService.actionName(handler.getActionCode()),
                        handler.getHandlerRole(),
                        IntakeStageHandlerService.roleName(handler.getHandlerRole()),
                        handler.getUpdatedBy(),
                        handler.getUpdatedAt()))
                .toList();
        List<IntakeFlowConfigResponse.ActionOption> options = IntakeStageHandlerService.actionsOf(type).stream()
                .map(action -> new IntakeFlowConfigResponse.ActionOption(action, IntakeStageHandlerService.actionName(action)))
                .toList();
        return new IntakeFlowConfigResponse(codeOf(type), type, flowView, handlers, options);
    }

    /** 节点 ID → 固定审批人账号，保持入库顺序。没有节点时不查库：IN () 不是合法 SQL。 */
    private Map<Long, List<String>> approversByNode(List<Long> nodeIds) {
        if (nodeIds.isEmpty()) {
            return Map.of();
        }
        return flowMapper.findNodeApprovers(nodeIds).stream().collect(Collectors.groupingBy(
                IntakeFlowNodeApproverEntity::getNodeId, LinkedHashMap::new,
                Collectors.mapping(IntakeFlowNodeApproverEntity::getUserName, Collectors.toList())));
    }

    private Set<String> activeAccounts() {
        return userMapper.findActiveUsers().stream().map(UserOptionResponse::userName).collect(Collectors.toSet());
    }

    /** 启用账号的显示名，按账号名索引。没有显示名的用账号本身。 */
    private Map<String, String> displayNames() {
        Map<String, String> names = new HashMap<>();
        for (UserOptionResponse user : userMapper.findActiveUsers()) {
            if (user.userName() != null) {
                names.putIfAbsent(user.userName(), displayNameOf(user));
            }
        }
        return names;
    }

    private static IntakeUserRef ref(String userName, Map<String, String> names) {
        return new IntakeUserRef(userName, names.getOrDefault(userName, userName));
    }

    /** 查不到显示名时用账号本身，页面上至少看得出是谁。 */
    private static String displayNameOf(UserOptionResponse user) {
        String displayName = trimToNull(user.displayName());
        return displayName == null ? user.userName() : displayName;
    }

    private static String requireOption(String value, Set<String> allowed, String blankMessage, String invalidMessage) {
        String normalized = trimToNull(value);
        if (normalized == null) {
            throw new IllegalArgumentException(blankMessage);
        }
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException(invalidMessage);
        }
        return normalized;
    }

    private static List<String> distinct(List<String> values) {
        if (values == null) {
            return List.of();
        }
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String value : values) {
            String normalized = trimToNull(value);
            if (normalized != null) {
                distinct.add(normalized);
            }
        }
        // 同一节点同一审批人只有一行，重复提交时按一个算，不去撞唯一键。
        return List.copyOf(distinct);
    }

    private static String requireType(String typeCode) {
        String code = trimToNull(typeCode);
        String type = typeNameOf(code);
        if (type == null) {
            throw new IllegalArgumentException("需求类型不支持：" + (code == null ? "" : code));
        }
        return type;
    }

    private static String requireOperator(String operator) {
        String operatorName = trimToNull(operator);
        if (operatorName == null) {
            throw new IllegalArgumentException("用户不能为空");
        }
        return operatorName;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
