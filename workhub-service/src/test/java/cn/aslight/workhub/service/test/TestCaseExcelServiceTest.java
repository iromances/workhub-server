package cn.aslight.workhub.service.test;

import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-05：用例 Excel 按表头名识别，兼容 TestHub 模板；导出再导入分步预期不丢。 */
class TestCaseExcelServiceTest {
    private final TestCaseExcelService service = new TestCaseExcelService();

    @Test
    void readsTestHubTemplateByHeaderNamesAndSkipsBlankRows() throws IOException {
        byte[] bytes = workbook(new String[]{"用例标题*", "前置条件", "操作步骤*", "预期结果*", "优先级", "测试类型", "关联版本"},
                new String[][]{
                        {"渠道为通汇时生成并列对账单", "已有出账记录", "1. 进入合作方对账单页面\n2、选择渠道「通汇」\n3) 点生成", "对账单并列显示", "高", "API测试", "V1.0"},
                        {"", "", "", "", "", "", ""},
                        {"导出受权限控制", "", "未配权限的账号登录\n点导出", "提示无权限", "紧急", "功能测试", ""}});

        List<TestCaseExcelService.ImportRow> rows = service.read(new ByteArrayInputStream(bytes));

        assertEquals(2, rows.size(), "整行空白的跳过");
        assertEquals(2, rows.get(0).row(), "行号按 Excel 里的行，表头是第 1 行");
        assertEquals("渠道为通汇时生成并列对账单", rows.get(0).cell(TestCaseExcelService.TITLE));
        assertEquals("已有出账记录", rows.get(0).cell(TestCaseExcelService.PRECONDITIONS));
        assertEquals("高", rows.get(0).cell(TestCaseExcelService.PRIORITY));
        assertEquals("API测试", rows.get(0).cell(TestCaseExcelService.TYPE));
        assertEquals("", rows.get(0).cell(TestCaseExcelService.STEP_EXPECTED), "TestHub 的文件没有分步预期");
        assertEquals(List.of("进入合作方对账单页面", "选择渠道「通汇」", "点生成"),
                TestCaseExcelService.splitSteps(rows.get(0).cell(TestCaseExcelService.STEPS)), "行首的 1. 2、3) 都去掉");
        assertEquals(4, rows.get(1).row());
    }

    @Test
    void rejectsWorkbookWithoutRequiredHeader() throws IOException {
        byte[] bytes = workbook(new String[]{"标题", "步骤"}, new String[][]{{"a", "b"}});

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.read(new ByteArrayInputStream(bytes)));
        assertTrue(ex.getMessage().contains("缺少「用例标题」"));
    }

    @Test
    void exportThenImportKeepsStepLevelExpected() throws IOException {
        byte[] bytes = service.write(List.of(
                new TestCaseResponse(7L, "TC2026120001", "BL000001", "saps", 3L, "对账单管理 / 对账单", "通汇并列对账单",
                        "已有出账记录", List.of(new TestCaseStep(1, "进入对账单页面", "页面打开"), new TestCaseStep(2, "选渠道通汇\n再点生成", "")),
                        "并列显示", "无需造数", "P0", "API", "DRAFT", "MANUAL", null, "tester",
                        List.of(new TestCaseResponse.LinkedIntake(303L, "NEW", null)), 0L, "tester", null, null, null),
                new TestCaseResponse(8L, "TC2026120002", "BL000001", "", 0L, null, "登录失败锁定", null,
                        List.of(new TestCaseStep(1, "连续输错 5 次", "提示锁定")), "账号锁定", null, "P2", "FUNCTION", "REVIEWED",
                        "MANUAL", null, "tester", List.of(), 0L, "tester", null, null, null)));

        List<TestCaseExcelService.ImportRow> rows = service.read(new ByteArrayInputStream(bytes));

        assertEquals(2, rows.size());
        // 导出按传入顺序写，不重新排序
        TestCaseExcelService.ImportRow first = rows.get(0);
        assertEquals("", first.cell(TestCaseExcelService.CASE_NO), "用例编号是库里的，导入时忽略，重新取号");
        assertEquals("通汇并列对账单", first.cell(TestCaseExcelService.TITLE));
        assertEquals(List.of("进入对账单页面", "选渠道通汇 再点生成"), TestCaseExcelService.splitSteps(first.cell(TestCaseExcelService.STEPS)),
                "步骤里的换行并成一行，保证和分步预期逐行对齐");
        List<String> expected = TestCaseExcelService.splitStepExpected(first.cell(TestCaseExcelService.STEP_EXPECTED), 2);
        assertEquals(List.of("页面打开", ""), expected);
        assertEquals("紧急", first.cell(TestCaseExcelService.PRIORITY), "优先级按 TestHub 的写法导出");
        assertEquals("API测试", first.cell(TestCaseExcelService.TYPE));
        assertEquals("", first.cell(TestCaseExcelService.MODULE_PATH), "归属由导入页面选，不读 Excel 里的");
        assertEquals("", first.cell(TestCaseExcelService.LINKED_INTAKES), "关联需求在库里，导入时不读");
    }

    @Test
    void templateHasHeadersExampleAndGuide() throws IOException {
        List<TestCaseExcelService.ImportRow> rows = service.read(new ByteArrayInputStream(service.template()));

        assertEquals(1, rows.size(), "一行示例");
        assertEquals("高", rows.get(0).cell(TestCaseExcelService.PRIORITY));
        assertEquals(List.of("进入合作方对账单页面", "选择渠道「通汇」", "点生成"),
                TestCaseExcelService.splitSteps(rows.get(0).cell(TestCaseExcelService.STEPS)));
        assertEquals(List.of("页面打开成功", "渠道筛选生效", "提示生成成功"),
                TestCaseExcelService.splitStepExpected(rows.get(0).cell(TestCaseExcelService.STEP_EXPECTED), 3));
    }

    private static byte[] workbook(String[] headers, String[][] rows) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            org.apache.poi.ss.usermodel.Sheet sheet = workbook.createSheet("用例");
            Row header = sheet.createRow(0);
            for (int column = 0; column < headers.length; column++) {
                header.createCell(column).setCellValue(headers[column]);
            }
            for (int index = 0; index < rows.length; index++) {
                Row row = sheet.createRow(index + 1);
                for (int column = 0; column < rows[index].length; column++) {
                    row.createCell(column).setCellValue(rows[index][column]);
                }
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }
}
