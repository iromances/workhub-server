package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberDepartmentRow;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import cn.aslight.workhub.model.system.WecomSyncResponse;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 企微通讯录同步（REQ-1c3cc2f0）。每轮先调企微取部门和在职成员，再和本地镜像比较算出变更计划：镜像表只写有变化的行；
 * 在职成员按「已关联、建议关联、自动建号」归类；本轮没有返回的成员视为离开，其账号被停用。预览和执行共用同一份计划，
 * 执行整体在一个事务里。
 */
@Service
public class WecomContactSyncService {

    static final String DEFAULT_ROLE_CODE = "NORMAL_USER";
    private static final String BUILT_IN_ADMIN = "admin";
    private static final int PREVIEW_LIMIT = 50;
    private static final int MAX_TEXT_LENGTH = 128;
    private static final int MAX_USER_NAME_LENGTH = 64;
    /** 单轮离开人数达到这个数或上次在职人数的这个比例时视为异常（可见范围被调整、企微返回不完整），本轮不停用。 */
    private static final int MIN_LEFT_FOR_GUARD = 5;
    private static final double LEFT_RATIO_FOR_GUARD = 0.3;
    private static final Pattern USER_NAME_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9._-]*$");
    private static final int QUERY_BATCH_SIZE = 500;

    private final WecomUserLinkService credentialSource;
    private final WecomContactClient client;
    private final WecomContactMapper contactMapper;
    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final WecomContactSyncStore store;
    /** 定时触发和手动触发共用，避免两轮同步同时落库。 */
    private final AtomicBoolean running = new AtomicBoolean();

    public WecomContactSyncService(WecomUserLinkService credentialSource,
                                   WecomContactClient client,
                                   WecomContactMapper contactMapper,
                                   SysUserMapper userMapper,
                                   SysRoleMapper roleMapper,
                                   WecomContactSyncStore store) {
        this.credentialSource = credentialSource;
        this.client = client;
        this.contactMapper = contactMapper;
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.store = store;
    }

    /** 页面点「同步企微通讯录」：dryRun 只返回计划不写库；同步进行中直接报错。 */
    public WecomSyncResponse sync(boolean dryRun) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalArgumentException("企微通讯录同步进行中，请稍后再试");
        }
        try {
            WecomUserLinkService.Credential credential = credentialSource.credential();
            List<WecomContactClient.Department> departments = client.departments(credential.corpId(), credential.secret());
            List<WecomContactClient.Member> employed = client.members(credential.corpId(), credential.secret()).stream()
                    .filter(WecomContactClient.Member::employed)
                    .sorted(Comparator.comparing(WecomContactClient.Member::userid))
                    .toList();
            SyncPlan plan = plan(departments, employed, readState(employed), findDefaultRoleId(), LocalDateTime.now());
            if (!dryRun) {
                store.apply(plan);
            }
            return toResponse(plan, dryRun);
        } finally {
            running.set(false);
        }
    }

    static final String FIRST_RUN_REQUIRED = "企微通讯录还没有做过首次同步：请在账号管理里点「同步企微通讯录」，预览后确认执行；之后由本任务定时同步";

    /**
     * 定时触发。未配置凭据或已有同步在跑时跳过，不记为失败。通讯录还从没同步过时也不执行：第一次同步会成批建号，
     * 必须由管理员在页面预览后确认，之后才交给本任务。其余失败抛出，由任务框架记录。
     */
    public void runScheduled() {
        if (credentialSource.findCredential() == null || running.get()) {
            return;
        }
        if (contactMapper.findMembers().isEmpty()) {
            throw new IllegalStateException(FIRST_RUN_REQUIRED);
        }
        try {
            sync(false);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    /** 只比较镜像行和部门关系；没有任何变化的行不会出现在计划里。 */
    static SyncPlan plan(List<WecomContactClient.Department> departments,
                         List<WecomContactClient.Member> employed,
                         SyncPlan.State state,
                         Long defaultRoleId,
                         LocalDateTime now) {
        List<WecomDepartmentEntity> newDepartments = new ArrayList<>();
        List<WecomDepartmentEntity> changedDepartments = new ArrayList<>();
        Map<Long, WecomDepartmentEntity> knownDepartments = new HashMap<>();
        state.departments().forEach(department -> knownDepartments.put(department.getId(), department));
        for (WecomContactClient.Department department : departments) {
            WecomDepartmentEntity entity = departmentEntity(department, now);
            WecomDepartmentEntity existing = knownDepartments.get(department.id());
            if (existing == null) {
                newDepartments.add(entity);
            } else if (!Objects.equals(existing.getName(), entity.getName())
                    || !Objects.equals(existing.getParentId(), entity.getParentId())
                    || !Objects.equals(existing.getSortOrder(), entity.getSortOrder())) {
                changedDepartments.add(entity);
            }
        }

        Map<String, WecomMemberEntity> knownMembers = new HashMap<>();
        state.members().forEach(member -> knownMembers.put(member.getWecomUserid(), member));
        Map<String, Long> nameCounts = new HashMap<>();
        List<WecomMemberEntity> newMembers = new ArrayList<>();
        List<WecomMemberEntity> changedMembers = new ArrayList<>();
        List<String> linkChangedUserids = new ArrayList<>();
        Map<String, List<Long>> links = new HashMap<>();
        Set<String> presentUserids = new HashSet<>();
        for (WecomContactClient.Member member : employed) {
            presentUserids.add(member.userid());
            nameCounts.merge(member.name(), 1L, Long::sum);
            WecomMemberEntity existing = knownMembers.get(member.userid());
            WecomMemberEntity entity = memberEntity(member, existing, now);
            if (existing == null) {
                newMembers.add(entity);
            } else if (!Objects.equals(existing.getName(), entity.getName())
                    || !Objects.equals(existing.getPosition(), entity.getPosition())
                    || !Objects.equals(existing.getWecomStatus(), entity.getWecomStatus())
                    || !Objects.equals(existing.getMainDepartmentId(), entity.getMainDepartmentId())
                    || !Boolean.TRUE.equals(existing.getActive())) {
                changedMembers.add(entity);
            }
            List<Long> fetchedLinks = member.departmentIds().stream().filter(Objects::nonNull).distinct().sorted().toList();
            List<Long> knownLinks = new ArrayList<>(state.links().getOrDefault(member.userid(), Set.of()));
            if (!fetchedLinks.equals(knownLinks)) {
                linkChangedUserids.add(member.userid());
                links.put(member.userid(), fetchedLinks);
            }
        }

        List<String> leftUserids = state.members().stream()
                .filter(member -> Boolean.TRUE.equals(member.getActive()) && !presentUserids.contains(member.getWecomUserid()))
                .map(WecomMemberEntity::getWecomUserid)
                .toList();
        int previousActiveCount = (int) state.members().stream().filter(member -> Boolean.TRUE.equals(member.getActive())).count();
        List<WecomContactSyncStore.Disable> toDisable = new ArrayList<>();
        for (String userid : leftUserids) {
            if (isDisableTarget(state.accountsByUserid().get(userid))) {
                toDisable.add(new WecomContactSyncStore.Disable(state.accountsByUserid().get(userid).getId(), userid));
            }
        }
        long guardLine = Math.max(MIN_LEFT_FOR_GUARD, (long) Math.ceil(previousActiveCount * LEFT_RATIO_FOR_GUARD));
        boolean disableGuarded = !toDisable.isEmpty() && leftUserids.size() >= guardLine;

        List<SyncPlan.SuggestedLink> suggestedLinks = new ArrayList<>();
        List<WecomContactSyncStore.NewAccount> toCreate = new ArrayList<>();
        List<WecomSyncResponse.Preview> ambiguous = new ArrayList<>();
        List<String> useridTakenByDeleted = new ArrayList<>();
        Set<Long> claimedAccountIds = new HashSet<>();
        Set<String> reservedUserNames = new HashSet<>(state.userNames());
        for (WecomContactClient.Member member : employed) {
            SysUserEntity linked = state.accountsByUserid().get(member.userid());
            if (linked != null && !Boolean.TRUE.equals(linked.getDeleted())) {
                continue;
            }
            List<SysUserEntity> candidates = state.unlinkedAccounts().stream()
                    .filter(account -> !BUILT_IN_ADMIN.equals(account.getUserName()) && !claimedAccountIds.contains(account.getId())
                            && (member.userid().equals(account.getUserName()) || member.name().equals(account.getDisplayName())))
                    .toList();
            if (candidates.size() == 1) {
                SysUserEntity candidate = candidates.getFirst();
                // 账号名等于企微 userid 是确定的对应关系；只靠昵称同名时，同名成员必须只有一个。
                if (member.userid().equals(candidate.getUserName()) || nameCounts.get(member.name()) == 1) {
                    claimedAccountIds.add(candidate.getId());
                    suggestedLinks.add(new SyncPlan.SuggestedLink(member.userid(), member.name(), candidate.getId(),
                            candidate.getUserName()));
                    continue;
                }
            }
            if (!candidates.isEmpty()) {
                ambiguous.add(new WecomSyncResponse.Preview(member.userid(), member.name(), "MANUAL"));
                continue;
            }
            if (linked != null) {
                useridTakenByDeleted.add(member.userid());
                continue;
            }
            String userName = userNameFor(member.userid(), reservedUserNames::contains);
            reservedUserNames.add(userName);
            toCreate.add(new WecomContactSyncStore.NewAccount(member.userid(), member.name(), userName));
        }

        List<String> warnings = new ArrayList<>();
        if (disableGuarded) {
            warnings.add("本轮有 " + leftUserids.size() + " 名企微成员消失，达到 " + guardLine + " 名的保护线，可能是应用可见范围被调整"
                    + "或企微返回不完整：本轮没有停用任何账号。确认属实后请在账号管理里手动停用。");
        }
        if (!ambiguous.isEmpty()) {
            warnings.add("有 " + ambiguous.size() + " 名企微成员与未关联账号同名但无法确定对应关系，没有自动建号，"
                    + "请先在账号管理里手工关联："
                    + ambiguous.stream().map(item -> item.name() + "（" + item.userid() + "）").collect(Collectors.joining("、")));
        }
        if (!useridTakenByDeleted.isEmpty()) {
            warnings.add("以下企微 userid 已被已删除的账号占用，无法自动建号：" + String.join("、", useridTakenByDeleted));
        }
        if (defaultRoleId == null && !toCreate.isEmpty()) {
            warnings.add("没有启用的 " + DEFAULT_ROLE_CODE + " 角色，自动建的账号没有授予角色");
        }
        return new SyncPlan(newDepartments, changedDepartments, newMembers, changedMembers, linkChangedUserids, links,
                leftUserids, toDisable, toCreate, suggestedLinks, ambiguous, defaultRoleId, previousActiveCount, disableGuarded,
                departments.size(), employed.size(), List.copyOf(warnings));
    }

    /** 企微 userid 能当用户名就直接用；纯数字等不符合规则或已被占用的，加 w 前缀、再冲突追加 -2、-3。 */
    static String userNameFor(String userid, Predicate<String> taken) {
        String cleaned = userid.replaceAll("[^A-Za-z0-9._-]", "");
        String base = USER_NAME_PATTERN.matcher(cleaned).matches() ? cleaned : "w" + cleaned;
        if (base.length() > MAX_USER_NAME_LENGTH - 4) {
            base = base.substring(0, MAX_USER_NAME_LENGTH - 4);
        }
        String candidate = base;
        int suffix = 2;
        while (taken.test(candidate)) {
            candidate = base + "-" + suffix++;
        }
        return candidate;
    }

    private SyncPlan.State readState(List<WecomContactClient.Member> employed) {
        List<WecomDepartmentEntity> departments = contactMapper.findDepartments();
        List<WecomMemberEntity> members = contactMapper.findMembers();
        List<String> existingUserids = members.stream().map(WecomMemberEntity::getWecomUserid).toList();
        Map<String, Set<Long>> links = new HashMap<>();
        for (List<String> batch : partitions(existingUserids)) {
            for (WecomMemberDepartmentRow row : contactMapper.findMembersWithDepartments(batch)) {
                if (row.getDepartmentId() != null) {
                    links.computeIfAbsent(row.getWecomUserid(), ignored -> new TreeSet<>()).add(row.getDepartmentId());
                }
            }
        }
        Set<String> accountUserids = new LinkedHashSet<>(existingUserids);
        employed.forEach(member -> accountUserids.add(member.userid()));
        Map<String, SysUserEntity> accounts = new HashMap<>();
        for (List<String> batch : partitions(new ArrayList<>(accountUserids))) {
            for (SysUserEntity account : userMapper.findByWecomUserids(batch)) {
                accounts.put(account.getWecomUserid(), account);
            }
        }
        return new SyncPlan.State(departments, members, links, accounts, userMapper.findUnlinked(),
                new HashSet<>(userMapper.findUserNames()));
    }

    private Long findDefaultRoleId() {
        SysRoleEntity role = roleMapper.findByCode(DEFAULT_ROLE_CODE);
        return role != null && Boolean.TRUE.equals(role.getEnabled()) ? role.getId() : null;
    }

    private static boolean isDisableTarget(SysUserEntity account) {
        return account != null
                && !Boolean.TRUE.equals(account.getDeleted())
                && "ACTIVE".equals(account.getStatus())
                && !BUILT_IN_ADMIN.equals(account.getUserName());
    }

    private static WecomDepartmentEntity departmentEntity(WecomContactClient.Department department, LocalDateTime now) {
        WecomDepartmentEntity entity = new WecomDepartmentEntity();
        entity.setId(department.id());
        entity.setName(truncate(department.name()));
        entity.setParentId(department.parentId());
        entity.setSortOrder(department.sortOrder());
        entity.setLastSeenAt(now);
        return entity;
    }

    private static WecomMemberEntity memberEntity(WecomContactClient.Member member, WecomMemberEntity existing, LocalDateTime now) {
        WecomMemberEntity entity = new WecomMemberEntity();
        entity.setWecomUserid(member.userid());
        entity.setName(truncate(member.name()));
        entity.setPosition(truncate(member.position()));
        entity.setWecomStatus(member.status());
        entity.setMainDepartmentId(member.mainDepartmentId());
        entity.setActive(true);
        entity.setFirstSeenAt(existing == null ? now : existing.getFirstSeenAt());
        entity.setLastSeenAt(now);
        return entity;
    }

    private static WecomSyncResponse toResponse(SyncPlan plan, boolean dryRun) {
        List<WecomSyncResponse.Preview> preview = new ArrayList<>();
        plan.suggestedLinks().forEach(link -> preview.add(
                new WecomSyncResponse.Preview(link.userid(), link.name(), "SUGGEST_LINK")));
        preview.addAll(plan.ambiguous());
        plan.toCreate().forEach(account -> preview.add(new WecomSyncResponse.Preview(account.userid(), account.name(), "CREATE")));
        String disableAction = plan.disableGuarded() ? "WOULD_DISABLE" : "DISABLE";
        plan.toDisable().forEach(disable -> preview.add(new WecomSyncResponse.Preview(disable.userid(), "", disableAction)));
        return new WecomSyncResponse(dryRun, plan.departmentCount(), plan.memberCount(), plan.createdCount(),
                plan.disabledCount(), plan.suggestedLinks().size(), plan.warnings(), preview.stream().limit(PREVIEW_LIMIT).toList());
    }

    private static String truncate(String value) {
        return value != null && value.length() > MAX_TEXT_LENGTH ? value.substring(0, MAX_TEXT_LENGTH) : value;
    }

    private static <T> List<List<T>> partitions(List<T> values) {
        if (values.isEmpty()) {
            return List.of();
        }
        List<List<T>> batches = new ArrayList<>();
        for (int start = 0; start < values.size(); start += QUERY_BATCH_SIZE) {
            batches.add(values.subList(start, Math.min(start + QUERY_BATCH_SIZE, values.size())));
        }
        return batches;
    }
}
