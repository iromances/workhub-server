package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用例评审（REQ-e28a2785）。一场评审挑一批用例、请几位评审人，每人每条给一个结论；结束时回写用例状态。
 */
public class TestReviewModels {
    private TestReviewModels() {
    }

    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";

    public static final String PENDING = "PENDING";
    public static final String PASS = "PASS";
    public static final String REJECT = "REJECT";

    /** 评审主记录。{@code reviewersJson} 是评审人账号数组。 */
    public static class Review {
        private Long id;
        private String reviewNo;
        private String title;
        private String status;
        private String reviewersJson;
        private String closedBy;
        private LocalDateTime closedAt;
        private String createdBy;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;

        public boolean open() { return OPEN.equals(status); }

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getReviewNo() { return reviewNo; }
        public void setReviewNo(String reviewNo) { this.reviewNo = reviewNo; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getReviewersJson() { return reviewersJson; }
        public void setReviewersJson(String reviewersJson) { this.reviewersJson = reviewersJson; }
        public String getClosedBy() { return closedBy; }
        public void setClosedBy(String closedBy) { this.closedBy = closedBy; }
        public LocalDateTime getClosedAt() { return closedAt; }
        public void setClosedAt(LocalDateTime closedAt) { this.closedAt = closedAt; }
        public String getCreatedBy() { return createdBy; }
        public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
        public LocalDateTime getCreatedAt() { return createdAt; }
        public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
        public LocalDateTime getUpdatedAt() { return updatedAt; }
        public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    }

    /** 某位评审人对某条用例的结论。 */
    public static class Item {
        private Long id;
        private Long reviewId;
        private Long caseId;
        private String reviewerUserName;
        private String conclusion;
        private String comment;
        private LocalDateTime reviewedAt;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getReviewId() { return reviewId; }
        public void setReviewId(Long reviewId) { this.reviewId = reviewId; }
        public Long getCaseId() { return caseId; }
        public void setCaseId(Long caseId) { this.caseId = caseId; }
        public String getReviewerUserName() { return reviewerUserName; }
        public void setReviewerUserName(String reviewerUserName) { this.reviewerUserName = reviewerUserName; }
        public String getConclusion() { return conclusion; }
        public void setConclusion(String conclusion) { this.conclusion = conclusion; }
        public String getComment() { return comment; }
        public void setComment(String comment) { this.comment = comment; }
        public LocalDateTime getReviewedAt() { return reviewedAt; }
        public void setReviewedAt(LocalDateTime reviewedAt) { this.reviewedAt = reviewedAt; }
    }

    /** 评审意见。{@code caseId} 为 0 表示整场评审的意见。 */
    public static class Comment {
        private Long id;
        private Long reviewId;
        private Long caseId;
        private String authorUserName;
        private String content;
        private LocalDateTime createdAt;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getReviewId() { return reviewId; }
        public void setReviewId(Long reviewId) { this.reviewId = reviewId; }
        public Long getCaseId() { return caseId; }
        public void setCaseId(Long caseId) { this.caseId = caseId; }
        public String getAuthorUserName() { return authorUserName; }
        public void setAuthorUserName(String authorUserName) { this.authorUserName = authorUserName; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public LocalDateTime getCreatedAt() { return createdAt; }
        public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    }

    /** 列表里的评审。{@code caseCount} 是这场评审的用例数，{@code concludedCount} 是已经给出全部结论的用例数。 */
    public record Summary(Long id, String reviewNo, String title, String status, List<String> reviewers,
                          long caseCount, long concludedCount, String createdBy, LocalDateTime createdAt,
                          String closedBy, LocalDateTime closedAt) {
        public Summary {
            reviewers = reviewers == null ? List.of() : List.copyOf(reviewers);
        }
    }

    /** 详情里的一条用例和各位评审人对它的结论。 */
    public record CaseItem(Long caseId, String caseNo, String caseTitle, String caseStatus,
                           List<CaseItem.Conclusion> conclusions) {
        public CaseItem {
            conclusions = conclusions == null ? List.of() : List.copyOf(conclusions);
        }

        public record Conclusion(String reviewerUserName, String conclusion, String comment, LocalDateTime reviewedAt) {
        }

        public boolean rejected() {
            return conclusions.stream().anyMatch(conclusion -> REJECT.equals(conclusion.conclusion()));
        }

        public boolean fullyConcluded() {
            return !conclusions.isEmpty() && conclusions.stream().noneMatch(conclusion -> PENDING.equals(conclusion.conclusion()));
        }
    }

    public record CommentView(Long id, Long caseId, String authorUserName, String content, LocalDateTime createdAt) {
    }

    public record Detail(Summary review, List<CaseItem> cases, List<CommentView> comments) {
        public Detail {
            cases = cases == null ? List.of() : List.copyOf(cases);
            comments = comments == null ? List.of() : List.copyOf(comments);
        }
    }
}
