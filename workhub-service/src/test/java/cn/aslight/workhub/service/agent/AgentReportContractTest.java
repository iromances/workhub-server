package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class AgentReportContractTest {
    static ObjectNode fixture() throws Exception {
        try (var in = AgentReportContractTest.class.getResourceAsStream("/agent/report-v2.json")) {
            return (ObjectNode) new ObjectMapper().readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
    @Test void threeReportTypesAndLongBodyValidateWithoutTruncation() throws Exception {
        for (String type : new String[]{"INSPECTION", "CODE_REVIEW", "GENERAL"}) {
            var result = fixture(); ((ObjectNode) result.path("report")).put("reportType", type).put("conclusion", "完整中文".repeat(30000));
            AgentReportContract.validate(result);
            assertEquals(120000, AgentReportContract.summary(result).length());
        }
    }
    @Test void uniqueFencedJsonWithIntroductionIsParsedWithoutRewriting() throws Exception {
        var result = fixture();
        assertEquals(result, AgentReportContract.extract("巡检完成。\n```json\n" + result + "\n```\n"));
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.extract("```json\n"+result+"\n```\n```json\n"+result+"\n```"));
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.extract("```json\n"+result.toString().substring(0,80)));
    }
    @Test void unknownVersionExtraFieldMissingFieldAndInvalidNestedTypeAreRejected() throws Exception {
        var result = fixture(); result.put("schemaVersion",3); assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(result));
        result.put("schemaVersion",2).put("injected","x"); assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(result));
        result.remove("injected"); ((ObjectNode)result.path("report")).remove("scope"); assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(result));
        var nested=fixture(); ((ObjectNode)nested.path("report").path("findings").get(0)).put("severity",7);
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(nested));
    }
    @Test void referencesDuplicatesAndFalseNormalAreRejected() throws Exception {
        var result=fixture(); ((ObjectNode)result.path("report").path("evidence").get(0)).put("targetKey","other-report");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(result));
        var duplicate=fixture(); ((tools.jackson.databind.node.ArrayNode)duplicate.path("report").path("checks")).add(duplicate.path("report").path("checks").get(0));
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(duplicate));
        var normal=fixture(); ((ObjectNode)normal.path("report")).put("assessment","NORMAL");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(normal));
    }
    @Test void generalReviewFindingsDoNotBecomeMonitoringIssues() throws Exception {
        var result=fixture(); assertEquals(1,AgentReportContract.problems(result).size());
        ((ObjectNode)result.path("report")).put("reportType","CODE_REVIEW");
        assertTrue(AgentReportContract.problems(result).isMissingNode());
        ((ObjectNode)result.path("report")).put("reportType","INSPECTION");
        ((ObjectNode)result.path("report").path("findings").get(0)).put("verificationStatus","UNVERIFIED");
        assertEquals(0,AgentReportContract.problems(result).size());
    }
    @Test void schemaCarriesChineseWritingGuidelinesForKeyFields() throws Exception {
        var schema = new ObjectMapper().readTree(AgentReportContract.SCHEMA);
        assertFalse(schema.path("description").asText().isBlank());
        var reportProps = schema.path("properties").path("report").path("properties");
        for (String field : new String[]{"title", "conclusion", "checks", "findings", "evidence", "actions", "limitations"}) {
            assertFalse(reportProps.path(field).path("description").asText().isBlank(), "missing description for report." + field);
        }
        assertFalse(reportProps.path("findings").path("items").path("properties").path("title").path("description").asText().isBlank());
        assertFalse(reportProps.path("evidence").path("items").path("properties").path("targetType").path("description").asText().isBlank());
    }
    private static ObjectNode introducer(String commit) throws Exception {
        var node=(ObjectNode) new ObjectMapper().readTree("""
                {"repository":"scf-order","file":"src/OrderLimit.java","line":88,
                 "committedAt":"2026-11-28T17:42:10+08:00","authorName":"CaiRui","authorEmail":"cairui@xxt.com",
                 "relatedRequirement":"202610190007 订单限额","basis":"repository_blame 第 88 行"}
                """);
        if (commit!=null) node.put("commit",commit);
        return node;
    }
    @Test void introducerIsAnOptionalClosedStructureOnFindings() throws Exception {
        var full=fixture(); ((ObjectNode)full.path("report").path("findings").get(0)).set("introducer",introducer("89abcdef0123456789abcdef0123456789abcdef"));
        AgentReportContract.validate(full);
        // 模型可能只带回短哈希或显式 null：都合法
        var shortSha=fixture(); ((ObjectNode)shortSha.path("report").path("findings").get(0)).set("introducer",introducer("89abcdef0"));
        AgentReportContract.validate(shortSha);
        var explicitNull=fixture(); ((ObjectNode)explicitNull.path("report").path("findings").get(0)).putNull("introducer");
        AgentReportContract.validate(explicitNull);
        var allUnknown=fixture(); ((ObjectNode)allUnknown.path("report").path("findings").get(0)).set("introducer",
                new ObjectMapper().readTree("""
                        {"repository":null,"file":null,"line":null,"commit":null,"committedAt":null,"authorName":null,
                         "authorEmail":null,"relatedRequirement":null,"basis":"未能定位到提交"}
                        """));
        AgentReportContract.validate(allUnknown);
        AgentReportContract.validate(fixture());

        var unknown=fixture(); introducerOf(unknown).put("alias","lvliuhao");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(unknown));
        var badCommit=fixture(); introducerOf(badCommit).put("commit","not-a-sha");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(badCommit));
        var badLine=fixture(); introducerOf(badLine).put("line","88");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(badLine));
        var noBasis=fixture(); introducerOf(noBasis).remove("basis");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(noBasis));
        var blankBasis=fixture(); introducerOf(blankBasis).put("basis"," ");
        assertThrows(IllegalArgumentException.class, () -> AgentReportContract.validate(blankBasis));
    }
    private static ObjectNode introducerOf(ObjectNode report) throws Exception {
        var finding=(ObjectNode) report.path("report").path("findings").get(0);
        finding.set("introducer",introducer(null));
        return (ObjectNode) finding.path("introducer");
    }
    @Test void ticketableRequiresVerifiedUnresolvedGradedMonitoringFindingWithSignature() throws Exception {
        var result=fixture();
        var finding=(ObjectNode) result.path("report").path("findings").get(0);
        assertTrue(AgentReportContract.ticketable(finding));
        for (var change : new String[][]{{"verificationStatus","INFERRED"},{"verificationStatus","UNVERIFIED"},{"disposition","RESOLVED"},{"disposition","UNKNOWN"},
                {"severity","UNASSESSED"},{"severity","P3"},{"domain","CODE_QUALITY"},{"signature",""},{"signature",null}}) {
            var copy=fixture(); var f=(ObjectNode) copy.path("report").path("findings").get(0);
            if (change[1]==null) f.putNull(change[0]); else f.put(change[0],change[1]);
            assertFalse(AgentReportContract.ticketable(f), change[0]+"="+change[1]);
        }
        for (String severity : new String[]{"P0","P1","P2"}) {
            var copy=fixture(); ((ObjectNode) copy.path("report").path("findings").get(0)).put("severity",severity);
            assertTrue(AgentReportContract.ticketable(copy.path("report").path("findings").get(0)), severity);
        }
    }
}
