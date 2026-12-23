package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.system.UserOptionResponse;

import java.util.List;

/**
 * 把审批表单里填的姓名换算成 WorkHub 账号（REQ-d4ba7da5，Design 3.10）。
 * 先找显示名完全相同的启用账号，恰好一个才是它；找不到再找账号名完全相同的；都没有或者重名，算换不上，返回空。
 */
final class FormNameAccounts {

    private FormNameAccounts() {
    }

    static String resolve(UserMapper userMapper, String text) {
        String name = trimToNull(text);
        if (name == null || userMapper == null) {
            return null;
        }
        List<UserOptionResponse> byDisplayName = userMapper.findActiveByDisplayName(name);
        if (byDisplayName.size() == 1) {
            return byDisplayName.get(0).userName();
        }
        if (!byDisplayName.isEmpty()) {
            // 重名：不知道是哪一个人，不能猜。
            return null;
        }
        for (UserOptionResponse user : userMapper.findActiveUsers()) {
            if (name.equals(user.userName())) {
                return user.userName();
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
