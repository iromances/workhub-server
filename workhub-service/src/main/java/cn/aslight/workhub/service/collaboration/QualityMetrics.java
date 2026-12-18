package cn.aslight.workhub.service.collaboration;

import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

public record QualityMetrics(int due,int onTime,Double percent,Double median,Long p95,List<Long> backlog) {
    public static QualityMetrics of(int due,int onTime,List<Long> decisions,List<Long> backlog) {
        require(due>=0 && onTime>=0 && onTime<=due,"统计口径无效");
        var sorted=decisions.stream().sorted().toList();
        int n=sorted.size();
        return new QualityMetrics(due,onTime,due==0?null:100.0*onTime/due,
                n==0?null:(sorted.get((n-1)/2).doubleValue()+sorted.get(n/2))/2,
                n==0?null:sorted.get((int)Math.ceil(n*0.95)-1),List.copyOf(backlog));
    }

    public static List<String> sample(String batch,List<String> candidates) {
        var ordered=candidates.stream().distinct().sorted(Comparator.comparing(id->hash(batch+":"+id))).toList();
        return ordered.stream().limit((ordered.size()+9)/10).toList();
    }
}
