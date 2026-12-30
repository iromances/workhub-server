package cn.aslight.workhub.model.test;

import java.util.List;

/**
 * 「按系统复用」的候选（REQ-e28a2785）：需求涉及的每个系统下有哪些模块、各有多少在用用例、多少条回归集（P0、P1）。
 * 数字都是直接挂在该节点下的，不含下级。
 */
public record TestCaseReuseResponse(Long intakeId,
                                    String businessLineCode,
                                    long businessLineLevelCount,
                                    List<TestCaseReuseResponse.SystemCandidates> systems) {

    public record SystemCandidates(String systemName, long systemLevelCount, List<ModuleCandidates> modules) {
        public SystemCandidates {
            modules = modules == null ? List.of() : List.copyOf(modules);
        }
    }

    /**
     * 平铺的模块。{@code ancestorPath} 是只含祖先的原始路径，判断下级用：
     * 某个模块的下级，它的 {@code ancestorPath} 以「本模块.ancestorPath + 本模块编号 + /」开头。
     * {@code path} 是给人看的「上级 / 自己」。
     */
    public record ModuleCandidates(Long moduleId, Long parentId, String ancestorPath, String moduleName, String path,
                                   long total, long regression) {
    }

    public TestCaseReuseResponse {
        systems = systems == null ? List.of() : List.copyOf(systems);
    }
}
