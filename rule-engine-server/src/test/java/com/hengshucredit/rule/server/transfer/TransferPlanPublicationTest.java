package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.model.dto.RuleLifecycleActionRequest;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.service.RuleGovernanceSubmissionService;
import com.hengshucredit.rule.server.service.RuleLifecycleService;
import org.junit.Test;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class TransferPlanPublicationTest {
    @Test public void submitDoesNotExecuteScenariosAndStillPinsTheReviewedDraft() {
        var draft = new RuleRevision();
        draft.setId(19L);
        draft.setDefinitionId(7L);
        draft.setState("DRAFT");
        draft.setLockVersion(3);
        draft.setContentDigest("original");
        var lifecycle = new RuleLifecycleService() {
            @Override public RuleRevision getRevision(Long owner, Long id) {
                assertEquals(draft.getDefinitionId(), owner);
                assertEquals(draft.getId(), id);
                return draft;
            }
        };
        var submissions = new AtomicInteger();
        var submission = new RuleGovernanceSubmissionService(lifecycle, null, null, null, null) {
            @Override public RuleRevision submit(Long id, RuleLifecycleActionRequest action) {
                assertEquals(draft.getId(), id);
                assertEquals(draft.getLockVersion(), action.getExpectedLockVersion());
                assertEquals(draft.getContentDigest(), action.getExpectedContentDigest());
                submissions.incrementAndGet();
                var review = new RuleRevision();
                review.setGovernanceRequestId(88L);
                return review;
            }
        };
        var publication = new TransferPlanPublication(lifecycle, submission, null, null, null);
        Map<String,Object> step = Map.of("type","RULE", "delivery","SUBMIT", "targetId",7, "actionId",19,
                "digest","original", "lockVersion",3);
        assertEquals(Map.of("status", "PENDING", "approvalRequestId", 88L), publication.apply(step, "user"));
        draft.setLockVersion(4);
        assertThrows(IllegalStateException.class, () -> publication.apply(step, "user"));
        draft.setLockVersion(3);
        draft.setContentDigest("changed");
        assertThrows(IllegalStateException.class, () -> publication.apply(step, "user"));
        assertEquals(1, submissions.get());
    }
}
