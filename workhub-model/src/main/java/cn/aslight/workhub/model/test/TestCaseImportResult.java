package cn.aslight.workhub.model.test;

import java.util.List;

/** Excel 导入的结果（REQ-e28a2785）：成功的条数、失败的条数和每一行的原因。只有成功的行落库。 */
public record TestCaseImportResult(int successCount,
                                   int failureCount,
                                   List<TestCaseImportResult.Failure> failures) {

    /** 一行的失败原因；{@code row} 是 Excel 里的行号，第一行是表头。 */
    public record Failure(int row, String reason) {
    }

    public TestCaseImportResult {
        failures = failures == null ? List.of() : List.copyOf(failures);
    }
}
