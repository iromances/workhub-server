package cn.aslight.workhub.service.collaboration;

import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

final class Organization {
    private Organization() {}

    static List<String> path(Map<String,String> parents,String leaf) {
        var seen=new LinkedHashSet<String>();
        for (String node=leaf;node!=null;node=parents.get(node)) {
            if (!parents.containsKey(node) || !seen.add(node) || seen.size()>5) throw conflict("上级不存在、组织成环或超过五层");
        }
        return List.copyOf(seen).reversed();
    }

    /** 各层只构成权限上限。叶节点仍须匹配具体主体，父节点不获得任何子级读权。 */
    static String ceiling(boolean enabled) {
        if (!enabled) return " and t.parent_id is null ";
        String nested="p4.parent_id is null";
        for (int level=4;level>=1;level--) {
            String p="p"+level, a="a"+level, child=level==1?"t":"p"+(level-1);
            nested="("+child+".parent_id is null or exists (select 1 from pm_collab_team "+p+
                    " join pm_collab_grant_scope "+a+" on "+a+".team_id="+p+".id and "+a+".revision="+p+".version"+
                    " where "+p+".id="+child+".parent_id and "+p+".enabled=true and "+p+".valid_until>:at"+
                    " and "+a+".revoked_at is null and "+a+".valid_until>:at and "+a+".line_code=g.line_code"+
                    " and "+a+".env_code=g.env_code and "+a+".action_code=g.action_code and "+nested+"))";
        }
        return " and "+nested;
    }
}
