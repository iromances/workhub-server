package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.intake.WecomApprovalParser.Field;
import cn.aslight.workhub.service.intake.WecomApprovalParser.Media;
import cn.aslight.workhub.service.intake.WecomApprovalParser.Parsed;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WecomApprovalParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void developmentFormKeepsChineseLabelsAndSeparatesFormNotesFromComments() {
        Parsed result = parse("""
                {
                  "applyer":{"name":"示例申请人","party_name":"示例部门"},
                  "apply_data":{"contents":[
                    {"control":"Text","title":[{"text":"Name","lang":"en"},{"text":"需求名称","lang":"zh_CN"}],
                     "value":{"text":"增加导出","files":[],"children":[]}},
                    {"control":"Textarea","title":[{"text":"备注"}],"value":{"text":"保留链接 https://example.org/plan"}},
                    {"control":"Selector","title":[{"text":"关联项目"}],"value":{"selector":{"options":[
                      {"key":"internal-1","value":[{"lang":"en","text":"One"},{"lang":"zh_CN","text":"项目甲"}]},
                      {"key":"internal-2","value":[{"text":"项目乙"}]}
                    ]}}},
                    {"control":"Date","title":[{"text":"预估完成时间"}],"value":{"date":{"type":"day","s_timestamp":"1704038400"}}},
                    {"control":"Number","title":[{"text":"预估工时"}],"value":{"new_number":"2.50"}},
                    {"control":"Contact","title":[{"text":"抄送"}],"value":{"members":[{"name":"示例成员"},{"userid":"hidden"}]}},
                    {"control":"Contact","title":[{"text":"申请部门"}],"value":{"departments":[{"name":"业务部"}]}},
                    {"control":"Tips","title":[{"text":"说明"}],"value":{}},
                    {"control":"Contact","title":[{"text":"开发负责人"}],"value":{"members":[]}}
                  ]},
                  "comments":[{"commentcontent":"附表已补充"}]
                }
                """);

        assertEquals("示例申请人", result.applicant());
        assertEquals("示例部门", result.department());
        assertEquals(List.of(
                new Field("需求名称", "增加导出"), new Field("备注", "保留链接 https://example.org/plan"),
                new Field("关联项目", "项目甲、项目乙"), new Field("预估完成时间", "2024-01-01"),
                new Field("预估工时", "2.50"), new Field("抄送", "示例成员、待核实"),
                new Field("申请部门", "业务部")), result.fields());
        assertEquals(List.of("附表已补充"), result.comments());
    }

    @Test
    void operationsFormKeepsDistinctRowsAndMergesAttachmentsAcrossSources() {
        Parsed result = parse("""
                {
                  "applyer":{"userid":"internal-applicant","partyid":"internal-party"},
                  "apply_data":{"contents":[
                    {"control":"Textarea","title":[{"text":"需求描述"}],"value":{"text":"提取统计表"}},
                    {"control":"Table","title":[{"text":"明细"}],"value":{"children":[
                      {"list":[
                        {"title":[{"text":"数据项"}],"value":{"text":"项目一"}},
                        {"title":[{"text":"文件"}],"value":{"files":[{"file_id":"form","file_name":"../表格.xlsx"}]}}
                      ]},
                      {"list":[
                        {"title":[{"text":"数据项"}],"value":{"text":"项目二"}},
                        {"title":[{"text":"时点"}],"value":{"date":{"type":"hour","s_timestamp":1704067200}}}
                      ]}
                    ]}},
                    {"control":"File","title":[{"text":"资料"}],"value":{"files":[{"file_id":"other"}]}}
                  ]},
                  "process_list":{"node_list":[{"sub_node_list":[
                    {"speech":"同意","media_ids":["form","extra"]},{"speech":"同意","media_ids":[]}
                  ]}]},
                  "sp_record":[{"details":[{"speech":"同意","media_id":["extra"]},{"speech":"补充统计口径","media_id":["legacy"]}]}],
                  "comments":[{"commentcontent":"参考附表","media_id":["form","extra"]},{"media_id":["comment"]}]
                }
                """);

        assertEquals("待核实", result.applicant());
        assertEquals("待核实", result.department());
        assertEquals(List.of(new Field("需求描述", "提取统计表"),
                new Field("明细[1] / 数据项", "项目一"), new Field("明细[1] / 文件", "表格.xlsx"),
                new Field("明细[2] / 数据项", "项目二"), new Field("明细[2] / 时点", "2024/01/01 08:00"),
                new Field("资料", "附件 2")), result.fields());
        assertEquals(List.of("同意", "同意", "补充统计口径"), result.opinions());
        assertEquals(List.of("参考附表"), result.comments());
        assertEquals(List.of(new Media("form", "表格.xlsx"), new Media("other", ""),
                new Media("extra", ""), new Media("legacy", ""), new Media("comment", "")), result.media());
    }

    @Test
    void emptyAndUnrecognizedValuesNeverExposeInternalIdentifiers() {
        Parsed result = parse("""
                {"apply_data":{"contents":[
                  {"id":"internal-control-id","value":{"selector":{"type":"single","options":[]}}},
                  {"title":[{"text":"选项"}],"value":{"selector":{"options":[{"key":"internal-option"}]}}},
                  {"title":[{"text":"其他"}],"value":{"custom":{"id":"internal-value"}}},
                  {"title":[{"text":"文件"}],"value":{"files":[{"file_id":"internal-file","name":"internal-file"}]}}
                ]}}
                """);

        assertEquals(List.of(new Field("选项", "待核实"), new Field("其他", "待核实（暂不支持该控件）"),
                new Field("文件", "附件 1")), result.fields());
        assertTrue(result.comments().isEmpty());
        assertTrue(result.opinions().isEmpty());
        assertTrue(parse("{}").media().isEmpty());
    }

    @Test
    void rejectsBrokenAttachmentsAndInvalidDatesWithoutEchoingPayload() {
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"apply_data":{"contents":[{"value":{"files":[{"file_name":"无法下载.xlsx"}]}}]}}
                """));
        assertThrows(IllegalArgumentException.class, () -> parse("""
                {"comments":[{"media_id":[""]}]}
                """));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> parse("""
                {"apply_data":{"contents":[{"value":{"date":{"s_timestamp":"private-invalid-value"}}}]}}
                """));
        assertEquals("企微审批日期无效，请核对原单", failure.getMessage());
    }

    private Parsed parse(String info) {
        return WecomApprovalParser.parse(mapper.readTree(info));
    }
}
