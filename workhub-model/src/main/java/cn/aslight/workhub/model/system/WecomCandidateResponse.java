package cn.aslight.workhub.model.system;

import java.util.List;

/**
 * 可以关联到某个账号的企微成员候选。
 */
public record WecomCandidateResponse(String userid,
                                     String name,
                                     String position,
                                     List<String> departmentNames) {
}
