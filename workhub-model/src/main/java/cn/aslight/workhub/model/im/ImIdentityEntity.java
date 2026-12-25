package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/** 平台用户与 WorkHub 账号的对应（REQ-f28567e3）。source 取 CREATE（新建分身时建立）、ADMIN（管理员对应）、AUTO（自动）。两边都唯一：一个平台用户只对应一个账号，一个账号也只对应一个平台用户。 */
public class ImIdentityEntity {

    public static final String SOURCE_CREATE = "CREATE";
    public static final String SOURCE_ADMIN = "ADMIN";
    public static final String SOURCE_AUTO = "AUTO";

    private Long id;
    private String platformUserId;
    private String platformDisplayName;
    private String platformEmail;
    private String username;
    private String source;
    private String boundBy;
    private LocalDateTime boundAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getImUserId() {
        return platformUserId;
    }

    public void setImUserId(String imUserId) {
        this.platformUserId = imUserId;
    }

    public String getImDisplayName() {
        return platformDisplayName;
    }

    public void setImDisplayName(String imDisplayName) {
        this.platformDisplayName = imDisplayName;
    }

    public String getImEmail() {
        return platformEmail;
    }

    public void setImEmail(String imEmail) {
        this.platformEmail = imEmail;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getBoundBy() {
        return boundBy;
    }

    public void setBoundBy(String boundBy) {
        this.boundBy = boundBy;
    }

    public LocalDateTime getBoundAt() {
        return boundAt;
    }

    public void setBoundAt(LocalDateTime boundAt) {
        this.boundAt = boundAt;
    }
}
