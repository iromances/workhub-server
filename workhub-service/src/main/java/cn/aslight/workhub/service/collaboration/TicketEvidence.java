package cn.aslight.workhub.service.collaboration;

import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 只比较平台回读事实。协作核查无工单写权限。 */
public final class TicketEvidence {
    private TicketEvidence() {}
    public record Delivery(String repository,String branch,String sha,String mr,boolean verified) {}
    public record Case(String key,String result,String evidenceHash) {}
    public record Check(String ticketId,String phase,String baselineDigest,String environmentCode,
                        List<Case> cases,List<String> limitations,String releaseVersion) {}

    public static String baseline(String ticket,Map<String,Delivery> expected,List<Delivery> actual,String reviewHash) {
        require(ticket.matches("[1-9][0-9]{0,31}") && !expected.isEmpty() && expected.size()==actual.size(),"交付仓库不完整");
        require(reviewHash!=null && reviewHash.matches("[0-9a-f]{64}"),"缺少审查证据");
        var sorted = new TreeMap<String,String>();
        for (var d:actual) {
            require(d.verified && d.equals(expected.get(d.repository)) && d.sha.matches("[0-9a-f]{40}"),"交付未核验或与预期不符");
            require(sorted.put(text(d.repository,200),hash(text(d.branch,200)) + d.sha + hash(text(d.mr,500)))==null,"仓库重复");
        }
        return hash(hash(ticket)+sorted.entrySet().stream().map(e->hash(e.getKey())+e.getValue()).reduce("",String::concat));
    }

    public static boolean check(Check check,String ticket,String baseline,String environment,Set<String> required,
                                boolean enabled,boolean triggered,String released) {
        if (!enabled || !triggered || !ticket.equals(check.ticketId) || !baseline.equals(check.baselineDigest)
                || !environment.equals(check.environmentCode) || check.limitations==null || required.isEmpty()) return false;
        if ("TICKET_VERIFY".equals(check.phase)) {
            if (released==null || released.isBlank() || !released.equals(check.releaseVersion)) return false;
        } else if (!"TICKET_ACCEPT".equals(check.phase)) return false;
        var seen = new HashSet<String>();
        for (var row:check.cases) if (!seen.add(row.key) || !"PASS".equals(row.result)
                || row.evidenceHash==null || !row.evidenceHash.matches("[0-9a-f]{64}")) return false;
        return seen.containsAll(required);
    }
}
