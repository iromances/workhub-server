package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentRunEntity;

import java.util.List;
import java.util.Map;

/**
 * 测试轮次自动执行的回写入口（REQ-e28a2785）。
 *
 * <p>平台工具 {@code report_test_case_results} 在本包里找到当前轮次、核对来源、读出参数和工作目录里的截图，
 * 然后交给它落库。由测试领域实现，这样员工这边不反过来依赖测试领域。</p>
 */
public interface TestCaseResultPort {

    /** 一条用例的回写。带了截图时后三个字段有值。 */
    record Result(Long caseId, String result, String reason, String evidenceFileName, String evidenceContentType, byte[] evidence) {
    }

    /** 回写一组结果。返回给模型的说明：收了几条、哪几条被拒和原因。用例不属于这一轮、已经回写过的都算被拒。 */
    Map<String, Object> report(AgentRunEntity run, List<Result> results);
}
