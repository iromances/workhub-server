package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.model.collaboration.Collaboration.Page;
import org.springframework.jdbc.core.RowMapper;
import java.util.*;
import java.util.function.Function;

/** 单次请求的分页上下文。计数和取页复用同一个带授权的查询，不对关联明细二次分页。 */
public final class PortalWindow {
    private final int start,size;
    private long total;

    private PortalWindow(int start,int size) {
        this.start=start;
        this.size=size;
    }

    static PortalWindow all() { return new PortalWindow(0,0); }

    public static <T> Page<T> read(int page,int size,Function<PortalWindow,List<T>> fetch) {
        var window=new PortalWindow(CollaborationRules.offset(page,size),size);
        var rows=fetch.apply(window);
        return new Page<>(rows,window.total,page,size);
    }

    private String bounded(CollaborationStore db,String sql,Map<String,?> args) {
        if(size==0) return sql;
        total=db.named.queryForObject("select count(*) from ("+sql+") authorized_rows",args,Long.class);
        return sql+" limit "+size+" offset "+start;
    }

    List<Map<String,Object>> rows(CollaborationStore db,String sql,Map<String,?> args) {
        return db.named.queryForList(bounded(db,sql,args),args);
    }

    <T> List<T> rows(CollaborationStore db,String sql,Map<String,?> args,RowMapper<T> mapper) {
        return db.named.query(bounded(db,sql,args),args,mapper);
    }
}
