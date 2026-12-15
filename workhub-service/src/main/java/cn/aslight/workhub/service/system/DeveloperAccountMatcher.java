package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 把 git 提交作者对到 WorkHub 账号（REQ-2c66af44 v2.2）。
 * 依次按「作者邮箱 = 账号邮箱」「作者邮箱的本地部分 = 账号名」「作者名 = 账号名」「作者名 = 显示名」匹配，均忽略大小写，命中即止；
 * 同一步里对上多人时优先该业务线成员，仍不唯一则视为未匹配。平台不猜测责任人：对不上就返回空。
 */
@Component
public class DeveloperAccountMatcher {
    private final UserMapper users;

    public DeveloperAccountMatcher(UserMapper users) {
        this.users = users;
    }

    /**
     * @param businessLine 业务线编码或名称，用于多人同名时优先该业务线成员；可为空
     * @return 匹配到的账号；对不上返回空
     */
    public Optional<UserIdentity> match(String authorName, String authorEmail, String businessLine) {
        List<UserIdentity> identities = users.findActiveUserIdentities();
        if (identities == null || identities.isEmpty()) return Optional.empty();

        String email = lower(authorEmail);
        if (email != null) {
            Optional<UserIdentity> matched = pick(identities.stream()
                    .filter(u -> email.equals(lower(u.email()))).toList(), businessLine);
            if (matched.isPresent()) return matched;
            int at = email.indexOf('@');
            if (at > 0) {
                String localPart = email.substring(0, at);
                matched = pick(identities.stream()
                        .filter(u -> localPart.equals(lower(u.userName()))).toList(), businessLine);
                if (matched.isPresent()) return matched;
            }
        }
        String name = lower(authorName);
        if (name == null) return Optional.empty();
        Optional<UserIdentity> matched = pick(identities.stream()
                .filter(u -> name.equals(lower(u.userName()))).toList(), businessLine);
        if (matched.isPresent()) return matched;
        return pick(identities.stream()
                .filter(u -> name.equals(lower(u.displayName()))).toList(), businessLine);
    }

    /** 命中一人直接返回；多人时只认该业务线成员里唯一的那一个，否则不算匹配。 */
    private Optional<UserIdentity> pick(List<UserIdentity> candidates, String businessLine) {
        if (candidates.isEmpty()) return Optional.empty();
        if (candidates.size() == 1) return Optional.of(candidates.getFirst());
        if (businessLine == null || businessLine.isBlank()) return Optional.empty();
        List<UserOptionResponse> memberRows = users.findBusinessLineMembers(businessLine);
        Set<String> members = memberRows == null ? Set.of() : memberRows.stream()
                .map(UserOptionResponse::userName)
                .map(DeveloperAccountMatcher::lower)
                .collect(Collectors.toSet());
        List<UserIdentity> preferred = candidates.stream()
                .filter(u -> members.contains(lower(u.userName())))
                .toList();
        return preferred.size() == 1 ? Optional.of(preferred.getFirst()) : Optional.empty();
    }

    private static String lower(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
    }
}
