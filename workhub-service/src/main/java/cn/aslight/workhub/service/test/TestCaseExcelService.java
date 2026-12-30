package cn.aslight.workhub.service.test;

import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 用例的 Excel 读写（REQ-e28a2785，Design 3.4）。按表头名识别列，兼容 TestHub 的导入模板和导出文件。
 *
 * <p>「操作步骤」一行一步。「分步预期」是 WorkHub 自己加的列，和操作步骤逐行对齐，
 * 导出再导入时每一步的预期不会丢；TestHub 的文件没有这一列，步骤的预期就是空的。</p>
 */
@Service
public class TestCaseExcelService {
    static final String CASE_NO = "用例编号";
    static final String TITLE = "用例标题";
    static final String PRECONDITIONS = "前置条件";
    static final String STEPS = "操作步骤";
    static final String EXPECTED = "预期结果";
    static final String PRIORITY = "优先级";
    static final String TYPE = "测试类型";
    static final String STEP_EXPECTED = "分步预期";
    static final String MODULE_PATH = "归属";
    static final String STATUS = "状态";
    static final String OWNER = "维护人";
    static final String LINKED_INTAKES = "关联需求";

    /** 导出的列：前 7 列和 TestHub 的模板同名同序，后面的几列导入时忽略。 */
    static final List<String> EXPORT_HEADERS = List.of(CASE_NO, TITLE, PRECONDITIONS, STEPS, EXPECTED, PRIORITY, TYPE,
            STEP_EXPECTED, MODULE_PATH, STATUS, OWNER, LINKED_INTAKES);
    private static final List<String> REQUIRED_HEADERS = List.of(TITLE, STEPS, EXPECTED);
    private static final List<String> IGNORED_HEADERS = List.of(CASE_NO, MODULE_PATH, STATUS, OWNER, LINKED_INTAKES, "关联项目", "关联版本", "作者", "创建时间", "描述");
    /** 步骤前面的序号或项目符号：1. 2、3) - * • */
    private static final Pattern STEP_NUMBERING = Pattern.compile("^\\s*(?:\\d+\\s*[.、)）]|[\\-*•])\\s*");

    /** 读到的一行：表头名（已去掉星号和空白）到单元格文字。 */
    public record ImportRow(int row, Map<String, String> cells) {
        public String cell(String header) {
            String value = cells.get(header);
            return value == null ? "" : value.trim();
        }
    }

    /** 读第一张工作表。表头里必须有「用例标题」「操作步骤」「预期结果」，整行空白的跳过。 */
    public List<ImportRow> read(InputStream in) throws IOException {
        try (Workbook workbook = WorkbookFactory.create(in)) {
            Sheet sheet = workbook.getSheetAt(0);
            Row headerRow = sheet.getRow(sheet.getFirstRowNum());
            if (headerRow == null) {
                throw new IllegalArgumentException("导入文件是空的");
            }
            DataFormatter formatter = new DataFormatter();
            Map<Integer, String> headers = new LinkedHashMap<>();
            for (Cell cell : headerRow) {
                String header = normalizeHeader(formatter.formatCellValue(cell));
                if (!header.isEmpty()) {
                    headers.put(cell.getColumnIndex(), header);
                }
            }
            for (String required : REQUIRED_HEADERS) {
                if (!headers.containsValue(required)) {
                    throw new IllegalArgumentException("导入文件的表头里缺少「" + required + "」。请用导入模板，不要改表头名");
                }
            }
            List<ImportRow> rows = new ArrayList<>();
            for (int index = headerRow.getRowNum() + 1; index <= sheet.getLastRowNum(); index++) {
                Row row = sheet.getRow(index);
                if (row == null) {
                    continue;
                }
                Map<String, String> cells = new LinkedHashMap<>();
                boolean blank = true;
                for (Map.Entry<Integer, String> header : headers.entrySet()) {
                    Cell cell = row.getCell(header.getKey());
                    String value = cell == null ? "" : formatter.formatCellValue(cell).trim();
                    if (!value.isEmpty()) {
                        blank = false;
                    }
                    cells.put(header.getValue(), value);
                }
                if (!blank) {
                    rows.add(new ImportRow(index + 1, cells));
                }
            }
            return rows;
        }
    }

    /** 「操作步骤」一行一步，去掉行首的序号或项目符号，空行不算。 */
    public static List<String> splitSteps(String text) {
        List<String> steps = new ArrayList<>();
        if (text == null) {
            return steps;
        }
        for (String line : text.split("\\r?\\n")) {
            String action = STEP_NUMBERING.matcher(line).replaceFirst("").trim();
            if (!action.isEmpty()) {
                steps.add(action);
            }
        }
        return steps;
    }

    /** 「分步预期」按行和操作步骤对齐；行数不够的步骤预期为空。 */
    static List<String> splitStepExpected(String text, int stepCount) {
        List<String> expected = new ArrayList<>();
        String[] lines = text == null ? new String[0] : text.split("\\r?\\n", -1);
        for (int index = 0; index < stepCount; index++) {
            expected.add(index < lines.length ? lines[index].trim() : "");
        }
        return expected;
    }

    static String stepsText(List<TestCaseStep> steps) {
        List<String> lines = new ArrayList<>();
        for (TestCaseStep step : steps) {
            lines.add(step.no() + ". " + oneLine(step.action()));
        }
        return String.join("\n", lines);
    }

    static String stepExpectedText(List<TestCaseStep> steps) {
        List<String> lines = new ArrayList<>();
        for (TestCaseStep step : steps) {
            lines.add(oneLine(step.expected()));
        }
        return String.join("\n", lines);
    }

    public byte[] write(List<TestCaseResponse> cases) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("用例");
            CellStyle headerStyle = workbook.createCellStyle();
            Font bold = workbook.createFont();
            bold.setBold(true);
            headerStyle.setFont(bold);
            Row header = sheet.createRow(0);
            for (int column = 0; column < EXPORT_HEADERS.size(); column++) {
                Cell cell = header.createCell(column);
                cell.setCellValue(EXPORT_HEADERS.get(column));
                cell.setCellStyle(headerStyle);
                sheet.setColumnWidth(column, column <= 4 ? 22 * 256 : 14 * 256);
            }
            int index = 1;
            for (TestCaseResponse item : cases) {
                Row row = sheet.createRow(index++);
                set(row, 0, item.caseNo());
                set(row, 1, item.title());
                set(row, 2, item.preconditions());
                set(row, 3, stepsText(item.steps()));
                set(row, 4, item.expectedResult());
                set(row, 5, TestCaseEntity.priorityLabel(item.priority()));
                set(row, 6, TestCaseEntity.typeLabel(item.caseType()));
                set(row, 7, stepExpectedText(item.steps()));
                set(row, 8, item.modulePath());
                set(row, 9, TestCaseEntity.statusLabel(item.status()));
                set(row, 10, item.ownerUserName());
                set(row, 11, item.linkedIntakes().stream().map(linked -> String.valueOf(linked.intakeId())).reduce((a, b) -> a + "," + b).orElse(""));
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /** 导入模板：一行表头加一行示例，第二张工作表是填写说明。 */
    public byte[] template() throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("用例导入模板");
            CellStyle headerStyle = workbook.createCellStyle();
            Font bold = workbook.createFont();
            bold.setBold(true);
            headerStyle.setFont(bold);
            Row header = sheet.createRow(0);
            List<String> headers = List.of(TITLE + "*", PRECONDITIONS, STEPS + "*", EXPECTED + "*", PRIORITY, TYPE, STEP_EXPECTED);
            for (int column = 0; column < headers.size(); column++) {
                Cell cell = header.createCell(column);
                cell.setCellValue(headers.get(column));
                cell.setCellStyle(headerStyle);
                sheet.setColumnWidth(column, 24 * 256);
            }
            Row example = sheet.createRow(1);
            set(example, 0, "渠道为通汇时生成并列对账单");
            set(example, 1, "已有一条渠道为通汇的出账记录，测试环境 TEST");
            set(example, 2, "1. 进入合作方对账单页面\n2. 选择渠道「通汇」\n3. 点生成");
            set(example, 3, "生成的对账单里合作方和渠道两列并列显示");
            set(example, 4, "高");
            set(example, 5, "功能测试");
            set(example, 6, "页面打开成功\n渠道筛选生效\n提示生成成功");

            Sheet guide = workbook.createSheet("填写说明");
            String[] lines = {
                    "带 * 的三列必填：用例标题、操作步骤、预期结果。",
                    "操作步骤一行一步，写不写序号都可以。",
                    "分步预期和操作步骤逐行对齐，写每一步的预期；不填也可以。",
                    "优先级可填 低 / 中 / 高 / 紧急，对应 P3 / P2 / P1 / P0；不填按「高」。",
                    "测试类型可填 功能测试 / 集成测试 / API测试 / UI测试 / 性能测试 / 安全测试；不填按功能测试。",
                    "不要改表头名。用例归属（业务线、系统、模块）在上传页面选，不写在 Excel 里。",
            };
            for (int index = 0; index < lines.length; index++) {
                guide.createRow(index).createCell(0).setCellValue(lines[index]);
            }
            guide.setColumnWidth(0, 90 * 256);
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /** 表头去掉星号和空白；WorkHub 导出里有、导入时不用的列返回空串。 */
    static String normalizeHeader(String raw) {
        String header = raw == null ? "" : raw.replace("*", "").trim();
        return IGNORED_HEADERS.contains(header) ? "" : header;
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s*\\r?\\n\\s*", " ").trim();
    }

    private static void set(Row row, int column, String value) {
        row.createCell(column).setCellValue(value == null ? "" : value);
    }
}
