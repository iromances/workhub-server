package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.ImIdentityEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** IM 用户与 WorkHub 账号的对应（REQ-f28567e3）。im_user_id 与 username 都唯一，重复对应时插入会因唯一索引失败。 */
@Mapper
public interface ImIdentityMapper {

    String COLUMNS = "id, im_user_id, im_display_name, im_email, username, source, bound_by, bound_at";

    @Select("SELECT " + COLUMNS + " FROM pm_im_identity WHERE im_user_id=#{imUserId}")
    ImIdentityEntity findByImUserId(@Param("imUserId") String imUserId);

    /** 某个 WorkHub 账号对应的 IM 用户；一个账号最多对应一个。 */
    @Select("SELECT " + COLUMNS + " FROM pm_im_identity WHERE username=#{username}")
    ImIdentityEntity findByUsername(@Param("username") String username);

    /** 全部已建立的对应，最近建立的在前。 */
    @Select("SELECT " + COLUMNS + " FROM pm_im_identity ORDER BY bound_at DESC, id DESC")
    List<ImIdentityEntity> findAll();

    @Insert("""
            INSERT INTO pm_im_identity(im_user_id,im_display_name,im_email,username,source,bound_by,bound_at)
            VALUES (#{imUserId},#{imDisplayName},#{imEmail},#{username},#{source},#{boundBy},#{boundAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ImIdentityEntity entity);

    /** 取消对应。 */
    @Delete("DELETE FROM pm_im_identity WHERE im_user_id=#{imUserId}")
    int deleteByImUserId(@Param("imUserId") String imUserId);
}
