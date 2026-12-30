package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestReviewCommentMapper;
import cn.aslight.workhub.dao.test.TestReviewItemMapper;
import cn.aslight.workhub.dao.test.TestReviewMapper;
import cn.aslight.workhub.dao.test.TestReviewSeqMapper;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestReviewConclusionRequest;
import cn.aslight.workhub.model.test.TestReviewCreateRequest;
import cn.aslight.workhub.model.test.TestReviewModels;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-06：发起评审、评审人给结论、结束时回写用例状态、谁能操作。 */
class TestReviewServiceTest {
    private final TestReviewMapper reviews = mock(TestReviewMapper.class);
    private final TestReviewItemMapper items = mock(TestReviewItemMapper.class);
    private final TestReviewCommentMapper comments = mock(TestReviewCommentMapper.class);
    private final TestReviewSeqMapper seqs = mock(TestReviewSeqMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final TestCaseService caseService = mock(TestCaseService.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestReviewService service = new TestReviewService(reviews, items, comments, seqs, cases, caseService,
            new ObjectMapper(), permissions);

    @Test
    void createRejectsDeprecatedOrMissingCaseAndMovesCasesIntoReview() {
        when(cases.findByIds(List.of(1L, 2L))).thenReturn(List.of(aCase(1L, "通过", TestCaseEntity.DRAFT), aCase(2L, "废弃的", TestCaseEntity.DEPRECATED)));

        IllegalArgumentException deprecated = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestReviewCreateRequest("第一场", List.of(1L, 2L), List.of("a", "b")), "tester"));
        assertTrue(deprecated.getMessage().contains("已废弃"));

        when(cases.findByIds(List.of(1L, 3L))).thenReturn(List.of(aCase(1L, "通过", TestCaseEntity.DRAFT)));
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestReviewCreateRequest("第一场", List.of(1L, 3L), List.of("a")), "tester"));
        assertTrue(missing.getMessage().contains("用例不存在：3"));

        when(cases.findByIds(List.of(1L))).thenReturn(List.of(aCase(1L, "通过", TestCaseEntity.DRAFT)));
        doAnswer(invocation -> {
            TestReviewModels.Review review = invocation.getArgument(0);
            review.setId(5L);
            return 1;
        }).when(reviews).insert(any(TestReviewModels.Review.class));
        when(reviews.findById(5L)).thenAnswer(invocation -> openReview("第一场", List.of("a", "b"), "tester"));

        TestReviewModels.Summary created = service.create(new TestReviewCreateRequest(" 第一场 ", List.of(1L, 1L), List.of("a", "b", "a")), "tester");

        ArgumentCaptor<TestReviewModels.Review> review = ArgumentCaptor.forClass(TestReviewModels.Review.class);
        verify(reviews).insert(review.capture());
        assertEquals("TR" + LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM")) + "0001", review.getValue().getReviewNo());
        assertEquals("[\"a\",\"b\"]", review.getValue().getReviewersJson(), "评审人去重");
        verify(items, times(2)).insert(any(TestReviewModels.Item.class));
        verify(cases).updateStatusBatch(List.of(1L), TestCaseEntity.IN_REVIEW, "tester");
        assertEquals(1L, created.caseCount());
        assertEquals(List.of("a", "b"), created.reviewers());
    }

    @Test
    void concludeIsOnlyForReviewersAndRejectNeedsAReason() {
        when(reviews.findById(5L)).thenReturn(openReview("第一场", List.of("a"), "tester"));

        AccessDeniedException outsider = assertThrows(AccessDeniedException.class,
                () -> service.conclude(5L, 1L, new TestReviewConclusionRequest("PASS", null), "someone"));
        assertTrue(outsider.getMessage().contains("发起人和评审人"));

        IllegalArgumentException noReason = assertThrows(IllegalArgumentException.class,
                () -> service.conclude(5L, 1L, new TestReviewConclusionRequest("REJECT", "  "), "a"));
        assertTrue(noReason.getMessage().contains("写一下问题"));

        TestReviewModels.Item item = new TestReviewModels.Item();
        item.setId(9L);
        when(items.find(5L, 1L, "a")).thenReturn(item);
        when(items.conclude(eq(9L), eq("REJECT"), eq("预期写错了"), any(LocalDateTime.class))).thenReturn(1);

        service.conclude(5L, 1L, new TestReviewConclusionRequest("reject", " 预期写错了 "), "a");

        verify(items).conclude(eq(9L), eq("REJECT"), eq("预期写错了"), any(LocalDateTime.class));

        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> service.conclude(5L, 1L, new TestReviewConclusionRequest("MAYBE", null), "a"));
        assertTrue(bad.getMessage().contains("PASS"));
    }

    @Test
    void closeSendsRejectedBackToDraftAndEverythingElseToReviewed() {
        TestReviewModels.Review review = openReview("第一场", List.of("a", "b"), "tester");
        when(reviews.findById(5L)).thenReturn(review);
        when(items.findByReviewId(5L)).thenReturn(List.of(
                item(1L, "a", "PASS"), item(1L, "b", "REJECT"),
                item(2L, "a", "PASS"), item(2L, "b", "PENDING"),
                item(3L, "a", "PASS")));
        when(cases.findByIds(anyList())).thenReturn(List.of(
                aCase(1L, "甲", TestCaseEntity.IN_REVIEW), aCase(2L, "乙", TestCaseEntity.IN_REVIEW),
                aCase(3L, "丙", TestCaseEntity.DEPRECATED)));
        when(cases.findById(1L)).thenReturn(aCase(1L, "甲", TestCaseEntity.IN_REVIEW));
        when(cases.findById(2L)).thenReturn(aCase(2L, "乙", TestCaseEntity.IN_REVIEW));
        when(cases.findById(3L)).thenReturn(aCase(3L, "丙", TestCaseEntity.DEPRECATED));
        when(reviews.close(eq(5L), eq("a"), any(LocalDateTime.class))).thenReturn(1);

        service.close(5L, "a");

        verify(cases).updateStatusBatch(List.of(1L), TestCaseEntity.DRAFT, "a");
        verify(cases).updateStatusBatch(List.of(2L), TestCaseEntity.REVIEWED, "a");
        verify(caseService).recordHistory(eq(1L), eq("REVIEW"), contains("退回修改"), anyList(), eq("a"));
        verify(caseService).recordHistory(eq(2L), eq("REVIEW"), contains("通过"), anyList(), eq("a"));
        verify(caseService, times(2)).recordHistory(anyLong(), anyString(), anyString(), anyList(), anyString());
        verify(reviews, times(1)).close(eq(5L), anyString(), any(LocalDateTime.class));
    }

    @Test
    void closeByOutsiderIsForbiddenAndClosedReviewRejectsMoreConclusions() {
        when(reviews.findById(5L)).thenReturn(openReview("第一场", List.of("a"), "tester"));

        assertThrows(AccessDeniedException.class, () -> service.close(5L, "someone"));
        verify(reviews, never()).close(anyLong(), anyString(), any());

        TestReviewModels.Review closed = openReview("第一场", List.of("a"), "tester");
        closed.setStatus(TestReviewModels.CLOSED);
        when(reviews.findById(5L)).thenReturn(closed);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.conclude(5L, 1L, new TestReviewConclusionRequest("PASS", null), "a"));
        assertTrue(ex.getMessage().contains("已经结束"));
    }

    @Test
    void detailGroupsConclusionsByCaseAndCountsFullyConcluded() {
        when(reviews.findById(5L)).thenReturn(openReview("第一场", List.of("a", "b"), "tester"));
        when(items.findByReviewId(5L)).thenReturn(List.of(
                item(1L, "a", "PASS"), item(1L, "b", "REJECT"), item(2L, "a", "PASS"), item(2L, "b", "PENDING")));
        when(cases.findByIds(List.of(1L, 2L))).thenReturn(List.of(aCase(1L, "甲", TestCaseEntity.IN_REVIEW), aCase(2L, "乙", TestCaseEntity.IN_REVIEW)));
        TestReviewModels.Comment comment = new TestReviewModels.Comment();
        comment.setId(1L);
        comment.setCaseId(1L);
        comment.setAuthorUserName("b");
        comment.setContent("第二条预期不对");
        when(comments.findByReviewId(5L)).thenReturn(List.of(comment));

        TestReviewModels.Detail detail = service.detail(5L);

        assertEquals(2, detail.cases().size());
        assertTrue(detail.cases().get(0).rejected());
        assertTrue(detail.cases().get(0).fullyConcluded(), "两个人的结论都给了才算齐");
        assertFalse(detail.cases().get(1).fullyConcluded(), "b 还没给结论");
        assertEquals(2L, detail.review().caseCount());
        assertEquals(1L, detail.review().concludedCount());
        assertEquals("第二条预期不对", detail.comments().get(0).content());
    }

    private static TestReviewModels.Review openReview(String title, List<String> reviewers, String creator) {
        TestReviewModels.Review review = new TestReviewModels.Review();
        review.setId(5L);
        review.setReviewNo("TR2026120001");
        review.setTitle(title);
        review.setStatus(TestReviewModels.OPEN);
        try {
            review.setReviewersJson(new ObjectMapper().writeValueAsString(reviewers));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        review.setCreatedBy(creator);
        return review;
    }

    private static TestReviewModels.Item item(Long caseId, String reviewer, String conclusion) {
        TestReviewModels.Item item = new TestReviewModels.Item();
        item.setReviewId(5L);
        item.setCaseId(caseId);
        item.setReviewerUserName(reviewer);
        item.setConclusion(conclusion);
        return item;
    }

    private static TestCaseEntity aCase(Long id, String title, String status) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setId(id);
        entity.setCaseNo("TC202612000" + id);
        entity.setTitle(title);
        entity.setStatus(status);
        return entity;
    }
}
