package cn.aslight.workhub.model.skill;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 技能的模型类合集（REQ-e28a2785）：版本、引用、请求、响应。都是简单数据，放在一起省得一个类一个文件。
 *
 * <p>请求里的 {@code name}、{@code description} 不是必填：正文里如果带着文件头，服务端从文件头里取。
 * 合并以后名称必须有，由服务端校验。</p>
 */
public final class SkillModels {
    private SkillModels() {
    }

    /** 技能的一个版本：文件头以下的正文。 */
    public static class Version {
        private Long id;
        private Long skillId;
        private Integer versionNo;
        private String bodyMd;
        private String bodyHash;
        private String changeNote;
        private String createdBy;
        private LocalDateTime createdAt;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getSkillId() { return skillId; }
        public void setSkillId(Long skillId) { this.skillId = skillId; }
        public Integer getVersionNo() { return versionNo; }
        public void setVersionNo(Integer versionNo) { this.versionNo = versionNo; }
        public String getBodyMd() { return bodyMd; }
        public void setBodyMd(String bodyMd) { this.bodyMd = bodyMd; }
        public String getBodyHash() { return bodyHash; }
        public void setBodyHash(String bodyHash) { this.bodyHash = bodyHash; }
        public String getChangeNote() { return changeNote; }
        public void setChangeNote(String changeNote) { this.changeNote = changeNote; }
        public String getCreatedBy() { return createdBy; }
        public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
        public LocalDateTime getCreatedAt() { return createdAt; }
        public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    }

    /** 谁引用了技能：某个 AI 场景或某个数字员工。 */
    public static class Ref {
        private Long id;
        private Long skillId;
        private String refType;
        private String refKey;
        private String createdBy;
        private LocalDateTime createdAt;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getSkillId() { return skillId; }
        public void setSkillId(Long skillId) { this.skillId = skillId; }
        public String getRefType() { return refType; }
        public void setRefType(String refType) { this.refType = refType; }
        public String getRefKey() { return refKey; }
        public void setRefKey(String refKey) { this.refKey = refKey; }
        public String getCreatedBy() { return createdBy; }
        public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
        public LocalDateTime getCreatedAt() { return createdAt; }
        public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    }

    /** 按技能编号分组的计数行（列别名 {@code id}、{@code total}）。 */
    public static class Count {
        private Long id;
        private Long total;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getTotal() { return total; }
        public void setTotal(Long total) { this.total = total; }
    }

    /** 新建技能。{@code skillCode} 是目录名，创建后不能改。 */
    public record SaveRequest(@NotBlank @Size(max = 64) String skillCode,
                              @Size(max = 128) String name,
                              @Size(max = 1024) String description,
                              @NotBlank @Size(max = 16) String scope,
                              @NotBlank String bodyMd,
                              @Size(max = 500) String changeNote) {
    }

    /** 修改技能：名称、什么时候用、正文；正文变了就升一个版本。 */
    public record UpdateRequest(@Size(max = 128) String name,
                                @Size(max = 1024) String description,
                                @NotBlank String bodyMd,
                                @Size(max = 500) String changeNote,
                                @NotNull Long expectedVersion) {
    }

    /** 停用、启用。 */
    public record StatusRequest(@NotBlank @Size(max = 16) String status,
                                @NotNull Long expectedVersion) {
    }

    /** 发布为公开技能、带版本。 */
    public record VersionRequest(@NotNull Long expectedVersion) {
    }

    /** 回退到某个版本：把那一版的正文复制成一个新版本。 */
    public record RollbackRequest(@NotNull Integer versionNo,
                                  @Size(max = 500) String changeNote,
                                  @NotNull Long expectedVersion) {
    }

    /** 给技能加一个引用。 */
    public record RefRequest(@NotBlank @Size(max = 32) String refType,
                             @NotBlank @Size(max = 128) String refKey) {
    }

    /**
     * 复制成自己的私人技能。两个都可以不填：{@code skillCode} 不填就沿用原目录名，被占用时自动加 {@code -copy} 后缀。
     * 想发布一个公开技能里已经有人用过的目录名，就在这里换一个。
     */
    public record CopyRequest(@Size(max = 64) String skillCode,
                              @Size(max = 128) String name) {
    }

    /** 列表里的一条技能。{@code editable} 是后端按作者和管理员权限算好的。 */
    public record Summary(Long id, String skillCode, String name, String description, String scope, String createdBy, String status,
                          Integer currentVersionNo, String source, String sourceOrigin, long refCount, Long version,
                          LocalDateTime createdAt, LocalDateTime updatedAt, boolean editable) {
    }

    /** 技能详情：列表字段加当前正文和引用。 */
    public record Detail(Long id, String skillCode, String name, String description, String scope, String createdBy, String status,
                         Integer currentVersionNo, String source, String sourceOrigin, long refCount, Long version,
                         LocalDateTime createdAt, LocalDateTime updatedAt, boolean editable, String bodyMd,
                         List<RefResponse> refs) {
    }

    public record VersionResponse(Long id, Integer versionNo, String bodyHash, String changeNote, String createdBy,
                                  LocalDateTime createdAt) {
    }

    /** 某一版的正文，回退前预览用。 */
    public record VersionBodyResponse(Long id, Integer versionNo, String bodyMd, String changeNote, String createdBy,
                                      LocalDateTime createdAt) {
    }

    public record RefResponse(Long id, String refType, String refKey, String createdBy, LocalDateTime createdAt) {
    }

    /** 可以被技能引用的对象：一个 AI 场景或一个数字员工，以及它已经绑定的技能。 */
    public record RefTargetResponse(String type, String key, String label, List<Long> skillIds) {
    }

    public static VersionResponse of(Version version) {
        return new VersionResponse(version.getId(), version.getVersionNo(), version.getBodyHash(), version.getChangeNote(),
                version.getCreatedBy(), version.getCreatedAt());
    }

    public static RefResponse of(Ref ref) {
        return new RefResponse(ref.getId(), ref.getRefType(), ref.getRefKey(), ref.getCreatedBy(), ref.getCreatedAt());
    }

    public static Summary summary(SkillEntity entity, long refCount, boolean editable) {
        return new Summary(entity.getId(), entity.getSkillCode(), entity.getName(), entity.getDescription(), entity.getScope(),
                entity.getCreatedBy(), entity.getStatus(), entity.getCurrentVersionNo(), entity.getSource(),
                entity.getSourceOrigin(), refCount, entity.getVersion(), entity.getCreatedAt(), entity.getUpdatedAt(), editable);
    }
}
