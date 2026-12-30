package cn.aslight.workhub.service.ops;

/** 给别的测试包用的入口：用种子模板（SeedsTemplateStore 只在本包可见）搭一个 FunctionCallService。 */
public final class SeedFunctionCalls {

    private SeedFunctionCalls() {
    }

    public static FunctionCallService with(XxlJobDatabaseQueryClient client) {
        return new FunctionCallService(new SeedsTemplateStore(), client);
    }
}
