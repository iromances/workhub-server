package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketIntroducerResponse;
import cn.aslight.workhub.service.intake.RepositoryBlameService;
import cn.aslight.workhub.service.system.DeveloperAccountMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 普通巡检、分级自动建单和延后转单共用提交人核验。报告中的姓名只作线索。 */
@Component
public class PatrolTicketAttribution {
    private static final Logger log = LoggerFactory.getLogger(PatrolTicketAttribution.class);
    private final RepositoryBlameService blame;
    private final DeveloperAccountMatcher accountMatcher;
    private final AgentReportMapper reports;
    private final ObjectMapper json;

    public PatrolTicketAttribution(RepositoryBlameService blame, DeveloperAccountMatcher accountMatcher,
                                   AgentReportMapper reports, ObjectMapper json) {
        this.blame = blame;
        this.accountMatcher = accountMatcher;
        this.reports = reports;
        this.json = json;
    }

    void fromReport(IterationTicketEntity ticket, PatrolAssessment state) {
        if (ticket.getDevOwner() != null || state.reportId == null || state.findingKey == null || state.runId == null) return;
        String hint = reports.findIntroducer(state.runId, state.reportId, state.findingKey, state.signature);
        if (hint == null || hint.isBlank()) return;
        try {
            fill(ticket, json.readTree(hint));
        } catch (tools.jackson.core.JacksonException ex) {
            log.warn("Invalid attribution data. reportId={}", state.reportId);
        }
    }

    IterationTicketIntroducerResponse fill(IterationTicketEntity ticket, JsonNode hint) {
        if (ticket.getDevOwner() != null) return null;
        var author = resolve(ticket.getBusinessLineCode(), hint);
        if (author == null) return null;
        if (ticket.getIntroducerJson() == null || "VERIFIED".equals(author.attributionStatus())) {
            ticket.setIntroducerJson(json.writeValueAsString(author));
        }
        ticket.setDevOwner(author.matchedUserName());
        if (ticket.getRepoName() == null) ticket.setRepoName(author.repository());
        return author;
    }

    IterationTicketIntroducerResponse resolve(String businessLineCode, JsonNode introducer) {
        if (introducer == null || !introducer.isObject()) return null;
        String repository = abbreviate(text(introducer, "repository"), 200);
        String commit = abbreviate(text(introducer, "commit"), 64);
        String committedAt = abbreviate(text(introducer, "committedAt"), 40);
        String authorName = abbreviate(text(introducer, "authorName"), 128);
        String authorEmail = abbreviate(text(introducer, "authorEmail"), 128);
        String status = "REPORTED";
        String file = abbreviate(text(introducer, "file"), 500);
        Integer line = introducer.path("line").isIntegralNumber() ? introducer.path("line").asInt() : null;
        if (repository != null && blame != null && (commit != null || file != null && line != null && line > 0)) {
            try {
                if (commit == null) {
                    var ranges = blame.blame(businessLineCode, repository, file, line, line, null).path("ranges");
                    if (ranges.size() == 1 && ranges.path(0).path("startLine").asInt() == line
                            && ranges.path(0).path("endLine").asInt() == line) {
                        commit = text(ranges.path(0), "commit");
                    }
                }
                var verified = commit == null ? java.util.Optional.<RepositoryBlameService.CommitAuthor>empty()
                        : blame.commitAuthor(businessLineCode, repository, commit);
                if (verified.isPresent()) {
                    commit = verified.get().id();
                    committedAt = abbreviate(verified.get().committedAt(), 40);
                    authorName = abbreviate(verified.get().authorName(), 128);
                    authorEmail = abbreviate(verified.get().authorEmail(), 128);
                    status = "VERIFIED";
                }
            } catch (RuntimeException ex) {
                log.warn("Commit verification failed. Ticket left unassigned. businessLineCode={}, errorType={}",
                        businessLineCode, ex.getClass().getSimpleName());
            }
        }
        if (commit == null && authorName == null && authorEmail == null) status = "NONE";

        String matchedUserName = null;
        String matchedDisplayName = null;
        if ("VERIFIED".equals(status) && (authorName != null || authorEmail != null) && accountMatcher != null) {
            try {
                var matched = accountMatcher.match(authorName, authorEmail, businessLineCode);
                if (matched.isPresent()) {
                    matchedUserName = matched.get().userName();
                    matchedDisplayName = matched.get().displayName();
                }
            } catch (RuntimeException ex) {
                log.warn("Developer account match failed. Ticket left unassigned. businessLineCode={}, errorType={}",
                        businessLineCode, ex.getClass().getSimpleName());
            }
        }
        return new IterationTicketIntroducerResponse(repository,
                file, line,
                commit, committedAt, authorName, authorEmail,
                abbreviate(text(introducer, "relatedRequirement"), 200),
                abbreviate(text(introducer, "basis"), 2000), status, matchedUserName, matchedDisplayName);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() && !value.asText().isBlank() ? value.asText().trim() : null;
    }

    private static String abbreviate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
