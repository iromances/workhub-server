package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import cn.aslight.workhub.model.system.WecomSyncResponse;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 企微通讯录同步的一轮变更计划（REQ-1c3cc2f0）。由 {@link WecomContactSyncService#plan} 根据企微返回和本地现状算出，
 * 预览和执行共用同一份计划，执行时整体落在一个事务里。
 */
record SyncPlan(List<WecomDepartmentEntity> newDepartments,
                List<WecomDepartmentEntity> changedDepartments,
                List<WecomMemberEntity> newMembers,
                List<WecomMemberEntity> changedMembers,
                /** 部门关系有变化（含新成员）的 userid，执行时先删后插。 */
                List<String> linkChangedUserids,
                Map<String, List<Long>> links,
                List<String> leftUserids,
                List<WecomContactSyncStore.Disable> toDisable,
                List<WecomContactSyncStore.NewAccount> toCreate,
                List<SuggestedLink> suggestedLinks,
                /** 与未关联账号同名但对应关系不唯一的成员，不建号，交给管理员手工关联。 */
                List<WecomSyncResponse.Preview> ambiguous,
                Long defaultRoleId,
                int previousActiveCount,
                boolean disableGuarded,
                int departmentCount,
                int memberCount,
                List<String> warnings) {

    /** 返回给页面的数量：预览和执行是同一份计划，所以预览看到的数量就是执行会落地的数量。 */
    int createdCount() {
        return toCreate.size();
    }

    int disabledCount() {
        return disableGuarded ? 0 : toDisable.size();
    }

    record SuggestedLink(String userid, String name, Long accountId, String accountUserName) {
    }

    /** 计算计划时读到的本地现状。 */
    record State(List<WecomDepartmentEntity> departments,
                 List<WecomMemberEntity> members,
                 Map<String, Set<Long>> links,
                 /** 按企微 userid 找到的账号，含已删除账号。 */
                 Map<String, SysUserEntity> accountsByUserid,
                 List<SysUserEntity> unlinkedAccounts,
                 /** 全部已有用户名，含已删除账号，自动建号时要避开。 */
                 Set<String> userNames) {
    }
}
