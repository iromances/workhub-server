package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.model.test.TestOptionsResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/** 测试页面的下拉选项（REQ-e28a2785）：启用的业务线和启用的账号。 */
@Service
public class TestOptionService {
    private final BusinessLineMapper lines;
    private final UserMapper users;

    public TestOptionService(BusinessLineMapper lines, UserMapper users) {
        this.lines = lines;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public TestOptionsResponse options() {
        List<TestOptionsResponse.BusinessLineOption> businessLines = new ArrayList<>();
        for (BusinessLineEntity line : lines.findAll(null)) {
            if (!Boolean.FALSE.equals(line.getEnabled())) {
                businessLines.add(new TestOptionsResponse.BusinessLineOption(line.getBusinessLineCode(), line.getBusinessLineName()));
            }
        }
        List<TestOptionsResponse.UserOption> userOptions = new ArrayList<>();
        for (UserOptionResponse user : users.findActiveUsers()) {
            userOptions.add(new TestOptionsResponse.UserOption(user.userName(), user.displayName()));
        }
        return new TestOptionsResponse(businessLines, userOptions);
    }
}
