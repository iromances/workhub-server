package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestReviewCommentMapper;
import cn.aslight.workhub.dao.test.TestReviewItemMapper;
import cn.aslight.workhub.dao.test.TestReviewMapper;
import cn.aslight.workhub.dao.test.TestReviewSeqMapper;
import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseHistoryEntity;
import cn.aslight.workhub.model.test.TestCaseHistoryResponse;
import cn.aslight.workhub.model.test.TestReviewConclusionRequest;
import cn.aslight.workhub.model.test.TestReviewCreateRequest;
import cn.aslight.workhub.model.test.TestReviewModels;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 用例评审（REQ-e28a2785，Design 3.4）。
 *
 * <p>发起时用例进「评审中」。结束时逐条判定：有一位评审人说「有问题」就退回草稿，其余（含还没给结论的）转「已评审」。</p>
 */
@Service
public class TestReviewService {
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final String STALE = "这场评审已经结束，不能再操作";

    private final TestReviewMapper reviews;
    private final TestReviewItemMapper items;
    private final TestReviewCommentMapper comments;
    private final TestReviewSeqMapper seqs;
    private final TestCaseMapper cases;
    private final TestCaseService caseService;
    private final ObjectMapper objectMapper;
    private final PermissionContextService permissions;

    public TestReviewService(TestReviewMapper reviews, TestReviewItemMapper items, TestReviewCommentMapper comments,
                             TestReviewSeqMapper seqs, TestCaseMapper cases, TestCaseService caseService,
                             ObjectMapper objectMapper, PermissionContextService permissions) {
        this.reviews = reviews;
        this.items = items;
        this.comments = comments;
        this.seqs = seqs;
        this.cases = cases;
        this.caseService = caseService;
        this.objectMapper = objectMapper;
        this.permissions = permissions;
    }

    public record Page(long total, List<TestReviewModels.Summary> items) {
    }

    @Transactional
    public TestReviewModels.Summary create(TestReviewCreateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        List<Long> caseIds = new ArrayList<>(new LinkedHashSet<>(request.caseIds()));
        List<String> reviewers = request.reviewers().stream().map(String::trim).distinct().toList();
        Map<Long, TestCaseEntity> found = new HashMap<>();
        for (TestCaseEntity entity : cases.findByIds(caseIds)) {
            found.put(entity.getId(), entity);
        }
        for (Long caseId : caseIds) {
            TestCaseEntity entity = found.get(caseId);
            if (entity == null) {
                throw new IllegalArgumentException("用例不存在：" + caseId);
            }
            if (entity.deprecated()) {
                throw new IllegalArgumentException("「" + entity.getTitle() + "」已废弃，不能进评审");
            }
        }
        TestReviewModels.Review review = new TestReviewModels.Review();
        review.setReviewNo(nextReviewNo());
        review.setTitle(request.title().trim());
        review.setStatus(TestReviewModels.OPEN);
        review.setReviewersJson(writeJson(reviewers));
        review.setCreatedBy(operator);
        reviews.insert(review);
        for (Long caseId : caseIds) {
            for (String reviewer : reviewers) {
                TestReviewModels.Item item = new TestReviewModels.Item();
                item.setReviewId(review.getId());
                item.setCaseId(caseId);
                item.setReviewerUserName(reviewer);
                items.insert(item);
            }
        }
        cases.updateStatusBatch(caseIds, TestCaseEntity.IN_REVIEW, operator);
        for (Long caseId : caseIds) {
            caseService.recordHistory(caseId, TestCaseHistoryEntity.ACTION_REVIEW, "进入评审「" + review.getTitle() + "」",
                    List.of(new TestCaseHistoryResponse.FieldChange("status", "状态", null, TestCaseEntity.statusLabel(TestCaseEntity.IN_REVIEW))),
                    operator);
        }
        return summary(reviews.findById(review.getId()), caseIds.size(), 0L);
    }

    @Transactional(readOnly = true)
    public Page page(String keyword, String status, int page, int pageSize) {
        String safeKeyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
        String safeStatus = status == null || status.isBlank() ? null : status.trim().toUpperCase();
        int size = Math.min(Math.max(pageSize, 1), 200);
        long total = reviews.count(safeKeyword, safeStatus);
        List<TestReviewModels.Review> rows = reviews.findPage(safeKeyword, safeStatus, size, (long) (Math.max(page, 1) - 1) * size);
        List<Long> ids = rows.stream().map(TestReviewModels.Review::getId).toList();
        Map<Long, Long> caseCounts = byId(ids.isEmpty() ? null : items.countCasesByReview(ids));
        Map<Long, Long> concluded = byId(ids.isEmpty() ? null : items.countConcludedCasesByReview(ids));
        List<TestReviewModels.Summary> result = new ArrayList<>();
        for (TestReviewModels.Review row : rows) {
            result.add(summary(row, caseCounts.getOrDefault(row.getId(), 0L), concluded.getOrDefault(row.getId(), 0L)));
        }
        return new Page(total, result);
    }

    @Transactional(readOnly = true)
    public TestReviewModels.Detail detail(Long id) {
        TestReviewModels.Review review = requireReview(id);
        List<TestReviewModels.Item> rows = items.findByReviewId(id);
        List<Long> caseIds = rows.stream().map(TestReviewModels.Item::getCaseId).distinct().toList();
        Map<Long, TestCaseEntity> found = new HashMap<>();
        if (!caseIds.isEmpty()) {
            for (TestCaseEntity entity : cases.findByIds(caseIds)) {
                found.put(entity.getId(), entity);
            }
        }
        Map<Long, List<TestReviewModels.CaseItem.Conclusion>> byCase = new LinkedHashMap<>();
        for (TestReviewModels.Item row : rows) {
            byCase.computeIfAbsent(row.getCaseId(), key -> new ArrayList<>()).add(
                    new TestReviewModels.CaseItem.Conclusion(row.getReviewerUserName(), row.getConclusion(), row.getComment(), row.getReviewedAt()));
        }
        List<TestReviewModels.CaseItem> caseItems = new ArrayList<>();
        long concluded = 0;
        for (Map.Entry<Long, List<TestReviewModels.CaseItem.Conclusion>> entry : byCase.entrySet()) {
            TestCaseEntity entity = found.get(entry.getKey());
            TestReviewModels.CaseItem caseItem = new TestReviewModels.CaseItem(entry.getKey(),
                    entity == null ? null : entity.getCaseNo(), entity == null ? null : entity.getTitle(),
                    entity == null ? null : entity.getStatus(), entry.getValue());
            if (caseItem.fullyConcluded()) {
                concluded++;
            }
            caseItems.add(caseItem);
        }
        List<TestReviewModels.CommentView> commentViews = new ArrayList<>();
        for (TestReviewModels.Comment comment : comments.findByReviewId(id)) {
            commentViews.add(new TestReviewModels.CommentView(comment.getId(), comment.getCaseId(),
                    comment.getAuthorUserName(), comment.getContent(), comment.getCreatedAt()));
        }
        return new TestReviewModels.Detail(summary(review, byCase.size(), concluded), caseItems, commentViews);
    }

    @Transactional
    public void conclude(Long reviewId, Long caseId, TestReviewConclusionRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestReviewModels.Review review = requireOpen(reviewId);
        requireReviewer(review, operator);
        String conclusion = request.conclusion().trim().toUpperCase();
        if (!List.of(TestReviewModels.PASS, TestReviewModels.REJECT).contains(conclusion)) {
            throw new IllegalArgumentException("评审结论只能是 PASS（通过）或 REJECT（有问题）");
        }
        if (TestReviewModels.REJECT.equals(conclusion) && (request.comment() == null || request.comment().isBlank())) {
            throw new IllegalArgumentException("说「有问题」时请写一下问题在哪");
        }
        TestReviewModels.Item item = items.find(reviewId, caseId, operator);
        if (item == null) {
            throw new IllegalArgumentException("这条用例不在这场评审里：" + caseId);
        }
        if (items.conclude(item.getId(), conclusion, blankToNull(request.comment()), LocalDateTime.now()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
    }

    @Transactional
    public void comment(Long reviewId, Long caseId, String content, String operator) {
        permissions.requireActiveUser(operator);
        TestReviewModels.Review review = requireOpen(reviewId);
        long target = caseId == null ? 0L : caseId;
        if (target > 0 && items.findByReviewId(reviewId).stream().noneMatch(item -> item.getCaseId().equals(target))) {
            throw new IllegalArgumentException("这条用例不在这场评审里：" + caseId);
        }
        TestReviewModels.Comment comment = new TestReviewModels.Comment();
        comment.setReviewId(reviewId);
        comment.setCaseId(target);
        comment.setAuthorUserName(operator);
        comment.setContent(content.trim());
        comments.insert(comment);
    }

    /** 结束评审并回写用例状态。发起人和评审人可以结束。 */
    @Transactional
    public TestReviewModels.Detail close(Long reviewId, String operator) {
        permissions.requireActiveUser(operator);
        TestReviewModels.Review review = requireOpen(reviewId);
        requireReviewer(review, operator);
        TestReviewModels.Detail detail = detail(reviewId);
        List<Long> rejected = new ArrayList<>();
        List<Long> passed = new ArrayList<>();
        for (TestReviewModels.CaseItem caseItem : detail.cases()) {
            TestCaseEntity entity = cases.findById(caseItem.caseId());
            if (entity == null || entity.deprecated()) {
                continue;
            }
            (caseItem.rejected() ? rejected : passed).add(caseItem.caseId());
        }
        if (reviews.close(reviewId, operator, LocalDateTime.now()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        settle(rejected, TestCaseEntity.DRAFT, "评审「" + review.getTitle() + "」结束：有问题，退回修改", operator);
        settle(passed, TestCaseEntity.REVIEWED, "评审「" + review.getTitle() + "」结束：通过", operator);
        return detail(reviewId);
    }

    private void settle(List<Long> caseIds, String status, String summary, String operator) {
        if (caseIds.isEmpty()) {
            return;
        }
        cases.updateStatusBatch(caseIds, status, operator);
        for (Long caseId : caseIds) {
            caseService.recordHistory(caseId, TestCaseHistoryEntity.ACTION_REVIEW, summary,
                    List.of(new TestCaseHistoryResponse.FieldChange("status", "状态", null, TestCaseEntity.statusLabel(status))), operator);
        }
    }

    private TestReviewModels.Review requireReview(Long id) {
        TestReviewModels.Review review = reviews.findById(id);
        if (review == null) {
            throw new IllegalArgumentException("评审不存在：" + id);
        }
        return review;
    }

    private TestReviewModels.Review requireOpen(Long id) {
        TestReviewModels.Review review = requireReview(id);
        if (!review.open()) {
            throw new IllegalArgumentException(STALE);
        }
        return review;
    }

    private void requireReviewer(TestReviewModels.Review review, String operator) {
        if (operator.equals(review.getCreatedBy()) || read(review.getReviewersJson()).contains(operator)) {
            return;
        }
        throw new AccessDeniedException("只有这场评审的发起人和评审人可以操作");
    }

    private TestReviewModels.Summary summary(TestReviewModels.Review review, long caseCount, long concludedCount) {
        return new TestReviewModels.Summary(review.getId(), review.getReviewNo(), review.getTitle(), review.getStatus(),
                read(review.getReviewersJson()), caseCount, concludedCount, review.getCreatedBy(), review.getCreatedAt(),
                review.getClosedBy(), review.getClosedAt());
    }

    private String writeJson(List<String> reviewers) {
        try {
            return objectMapper.writeValueAsString(reviewers);
        } catch (JacksonException ex) {
            throw new IllegalStateException("评审人序列化失败", ex);
        }
    }

    private List<String> read(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private String nextReviewNo() {
        String period = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        seqs.insertSeq(period);
        Integer last = seqs.lockSeq(period);
        int next = (last == null ? 0 : last) + 1;
        if (next > 9999) {
            throw new IllegalArgumentException("这个月的评审编号已经用到 9999，不能再新建");
        }
        seqs.updateSeq(period, next);
        return "TR" + period + String.format("%04d", next);
    }

    private static Map<Long, Long> byId(List<IdCount> counts) {
        Map<Long, Long> result = new HashMap<>();
        if (counts == null) {
            return result;
        }
        for (IdCount count : counts) {
            if (count.getId() != null && count.getTotal() != null) {
                result.put(count.getId(), count.getTotal());
            }
        }
        return result;
    }

    private static String blankToNull(String value) {
        String normalized = value == null ? "" : value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
