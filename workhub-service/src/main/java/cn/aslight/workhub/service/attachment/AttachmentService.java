package cn.aslight.workhub.service.attachment;

import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.dao.attachment.AttachmentMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 附件存储与关联服务。
 */
@Service
public class AttachmentService {

    public static final String INTAKE_SCREENSHOT = "INTAKE_SCREENSHOT";
    public static final String INTAKE_ATTACHMENT = "INTAKE_ATTACHMENT";
    public static final String INTAKE_DELIVERY_FILE = "INTAKE_DELIVERY_FILE";
    public static final String INTAKE_TODO_SCREENSHOT = "INTAKE_TODO_SCREENSHOT";
    public static final String USER_AVATAR = "USER_AVATAR";
    /** 未收录企微审批的附件（REQ-47e72fa4 v1.3）：业务 ID 指向企微审批同步表 pm_intake_wecom_approval 的主键。 */
    public static final String WECOM_APPROVAL_ATTACHMENT = "WECOM_APPROVAL_ATTACHMENT";
    /** 测试轮次用例的截图证据（REQ-e28a2785）：业务 ID 指向轮次用例表 pm_test_round_case 的主键。 */
    public static final String TEST_ROUND_EVIDENCE = "TEST_ROUND_EVIDENCE";

    private final AttachmentMapper attachmentMapper;

    public AttachmentService(AttachmentMapper attachmentMapper) {
        this.attachmentMapper = attachmentMapper;
    }

    @Transactional
    public void saveIntakeFiles(Long intakeId, List<MultipartFile> screenshots, List<MultipartFile> attachments) {
        storeFiles(intakeId, screenshots, INTAKE_SCREENSHOT);
        storeFiles(intakeId, attachments, INTAKE_ATTACHMENT);
    }

    /**
     * 保存需求补充材料。
     *
     * @param intakeId 待整理需求 ID
     * @param screenshots 需求截图
     * @param attachments 需求附件
     */
    @Transactional
    public void appendIntakeFiles(Long intakeId, List<MultipartFile> screenshots, List<MultipartFile> attachments) {
        saveIntakeFiles(intakeId, screenshots, attachments);
    }

    /**
     * 保存需求阶段推进过程中补充上传的数据文件。
     *
     * @param intakeId 待整理需求 ID
     * @param deliveryFiles 数据文件列表
     */
    @Transactional
    public void saveIntakeDeliveryFiles(Long intakeId, List<MultipartFile> deliveryFiles) {
        storeFiles(intakeId, deliveryFiles, INTAKE_DELIVERY_FILE);
    }

    /** 保存用户头像，内容只存数据库；返回头像附件 ID。 */
    @Transactional
    public Long saveUserAvatar(Long userId, MultipartFile file) {
        return storeSingleFile(userId, file, USER_AVATAR);
    }

    /** 按头像附件 ID 读取头像；附件不存在或不是头像时按头像不存在处理。 */
    public AttachmentResource loadUserAvatar(Long avatarId) {
        AttachmentEntity entity = attachmentMapper.findById(avatarId);
        if (entity == null || !USER_AVATAR.equals(entity.getBizType())) {
            throw new IllegalArgumentException("头像文件不存在");
        }
        return loadAsResource(avatarId);
    }

    /** 只删除头像记录；ID 指向其他业务的附件时不删除，避免头像地址被误填后误删附件。 */
    public void deleteUserAvatar(Long avatarId) {
        AttachmentEntity entity = attachmentMapper.findById(avatarId);
        if (entity != null && USER_AVATAR.equals(entity.getBizType())) {
            attachmentMapper.deleteById(avatarId);
        }
    }

    /** 保存待办截图，内容只存数据库。 */
    @Transactional
    public void saveTodoScreenshots(Long todoId, List<MultipartFile> files) {
        storeFiles(todoId, files, INTAKE_TODO_SCREENSHOT);
    }

    /** 待办截图清单，按待办 ID 分组并保持上传顺序；只读元数据，不读取附件内容。 */
    public Map<Long, List<AttachmentResponse>> mapTodoScreenshots(List<Long> todoIds) {
        if (todoIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<AttachmentResponse>> screenshots = new LinkedHashMap<>();
        for (AttachmentEntity entity : attachmentMapper.findByBizIds(INTAKE_TODO_SCREENSHOT, todoIds)) {
            screenshots.computeIfAbsent(entity.getBizId(), key -> new ArrayList<>()).add(toResponse(entity));
        }
        return screenshots;
    }

    /** 删除待办下的指定截图；截图是否属于该待办由调用方校验。 */
    public void deleteTodoScreenshots(Long todoId, List<Long> attachmentIds) {
        attachmentMapper.deleteByBizAndIds(INTAKE_TODO_SCREENSHOT, todoId, attachmentIds);
    }

    /** 删除待办下的全部截图。 */
    public void deleteAllTodoScreenshots(Long todoId) {
        attachmentMapper.deleteByBiz(INTAKE_TODO_SCREENSHOT, todoId);
    }

    // REQ-e28a2785：测试轮次用例的截图证据。张数、大小、类型的限制由测试轮次服务校验，这里只管存取。

    /** 给一条轮次用例存一张截图证据，返回这条用例现在的全部证据。 */
    @Transactional
    public List<AttachmentResponse> appendTestRoundEvidence(Long roundCaseId, MultipartFile file) {
        storeFiles(roundCaseId, List.of(file), TEST_ROUND_EVIDENCE);
        return listTestRoundEvidence(roundCaseId);
    }

    /** 同上，内容直接给字节数组：数字员工回写结果时从工作目录带出来的截图。 */
    @Transactional
    public void appendTestRoundEvidence(Long roundCaseId, String filename, String contentType, byte[] content) {
        persistFile(roundCaseId, prepareFile(filename, contentType, content), TEST_ROUND_EVIDENCE);
    }

    /** 一条轮次用例的截图证据，按上传顺序；只读元数据。 */
    public List<AttachmentResponse> listTestRoundEvidence(Long roundCaseId) {
        List<AttachmentResponse> items = new ArrayList<>();
        for (AttachmentEntity entity : attachmentMapper.findByBizIds(TEST_ROUND_EVIDENCE, List.of(roundCaseId))) {
            items.add(toResponse(entity));
        }
        return items;
    }

    /** 轮次用例的截图证据按轮次用例 ID 分组，轮次详情一次取齐；只读元数据。 */
    public Map<Long, List<AttachmentResponse>> mapTestRoundEvidence(List<Long> roundCaseIds) {
        Map<Long, List<AttachmentResponse>> evidence = new LinkedHashMap<>();
        if (roundCaseIds.isEmpty()) {
            return evidence;
        }
        for (AttachmentEntity entity : attachmentMapper.findByBizIds(TEST_ROUND_EVIDENCE, roundCaseIds)) {
            evidence.computeIfAbsent(entity.getBizId(), key -> new ArrayList<>()).add(toResponse(entity));
        }
        return evidence;
    }

    /** 删除一条轮次用例的一张截图；ID 指向其他业务的附件时不删。 */
    public void deleteTestRoundEvidence(Long roundCaseId, Long attachmentId) {
        attachmentMapper.deleteByBizAndIds(TEST_ROUND_EVIDENCE, roundCaseId, List.of(attachmentId));
    }

    public List<AttachmentResponse> listIntakeAttachments(Long intakeId) {
        List<AttachmentEntity> entities = attachmentMapper.findByBiz(
                intakeId,
                List.of(INTAKE_SCREENSHOT, INTAKE_ATTACHMENT, INTAKE_DELIVERY_FILE)
        );
        List<AttachmentResponse> items = new ArrayList<>(entities.size());
        for (AttachmentEntity entity : entities) {
            items.add(toResponse(entity));
        }
        return items;
    }

    /** 需求原始材料（截图与附件）的元数据清单，供输入版本引用；不读取附件内容。 */
    public List<AttachmentDigest> listIntakeMaterialDigests(Long intakeId) {
        return attachmentMapper.findDigestsByBiz(intakeId, List.of(INTAKE_SCREENSHOT, INTAKE_ATTACHMENT)).stream()
                .map(entity -> new AttachmentDigest(
                        entity.getId(),
                        entity.getFileName(),
                        entity.getFileSize(),
                        trimToNull(entity.getFileSha256())
                ))
                .toList();
    }

    public List<AttachmentFileContext> listIntakeFileContexts(Long intakeId) {
        return attachmentMapper.findByBizWithContent(intakeId, List.of(INTAKE_SCREENSHOT, INTAKE_ATTACHMENT)).stream()
                .map(entity -> new AttachmentFileContext(
                        entity.getId(),
                        INTAKE_SCREENSHOT.equals(entity.getBizType()) ? "截图" : "附件",
                        entity.getFileName(),
                        entity.getStoragePath(),
                        entity.getContentType(),
                        entity.getFileContent(),
                        entity.getFileSize(),
                        entity.getFileSha256()
                ))
                .toList();
    }

    public AttachmentResource loadAsResource(Long attachmentId) {
        AttachmentEntity entity = attachmentMapper.findByIdWithContent(attachmentId);
        if (entity == null) {
            throw new IllegalArgumentException("附件不存在");
        }
        byte[] content = resolveFileContent(entity);
        validateIntegrity(entity, content);
        return new AttachmentResource(entity, new ByteArrayResource(content));
    }

    /**
     * 删除需求截图或需求附件。
     *
     * <p>只允许删除需求原始材料，不删除阶段产出的数据文件。</p>
     *
     * @param intakeId 待整理需求 ID
     * @param attachmentId 附件 ID
     * @return 被删除的附件信息
     */
    @Transactional
    public AttachmentResponse deleteIntakeMaterial(Long intakeId, Long attachmentId) {
        AttachmentEntity entity = attachmentMapper.findById(attachmentId);
        if (entity == null
                || !intakeId.equals(entity.getBizId())
                || (!INTAKE_SCREENSHOT.equals(entity.getBizType()) && !INTAKE_ATTACHMENT.equals(entity.getBizType()))) {
            throw new IllegalArgumentException("需求附件不存在或不属于当前需求");
        }
        AttachmentResponse response = toResponse(entity);
        attachmentMapper.deleteById(attachmentId);
        deletePhysicalFile(entity.getStoragePath());
        return response;
    }

    /**
     * 替换需求截图或需求附件文件。
     *
     * <p>替换时保留附件 ID 和原附件类型，只更新文件内容和文件名。</p>
     *
     * @param intakeId 待整理需求 ID
     * @param attachmentId 附件 ID
     * @param file 新文件
     * @return 替换前后的附件信息
     */
    @Transactional
    public AttachmentReplaceResult replaceIntakeMaterial(Long intakeId, Long attachmentId, MultipartFile file) {
        AttachmentEntity entity = attachmentMapper.findById(attachmentId);
        if (entity == null
                || !intakeId.equals(entity.getBizId())
                || (!INTAKE_SCREENSHOT.equals(entity.getBizType()) && !INTAKE_ATTACHMENT.equals(entity.getBizType()))) {
            throw new IllegalArgumentException("需求附件不存在或不属于当前需求");
        }
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("替换文件不能为空");
        }

        AttachmentResponse before = toResponse(entity);
        String oldStoragePath = entity.getStoragePath();
        StoredFile storedFile = readFile(file);
        attachmentMapper.updateFile(
                attachmentId,
                storedFile.fileName(),
                storedFile.contentType(),
                storedFile.fileContent(),
                storedFile.fileSize(),
                storedFile.fileSha256()
        );
        deletePhysicalFile(oldStoragePath);
        AttachmentEntity updated = attachmentMapper.findById(attachmentId);
        return new AttachmentReplaceResult(before, toResponse(updated));
    }

    private void storeFiles(Long bizId, List<MultipartFile> files, String bizType) {
        if (files == null || files.isEmpty()) {
            return;
        }
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) {
                continue;
            }
            storeSingleFile(bizId, file, bizType);
        }
    }

    private Long storeSingleFile(Long bizId, MultipartFile file, String bizType) {
        return persistFile(bizId, readFile(file), bizType);
    }

    /** 保存由服务端取回的审批附件，复用上传文件的校验与摘要。 */
    @Transactional
    public void saveIntakeAttachment(Long intakeId, String filename, String contentType, byte[] content) {
        persistFile(intakeId, prepareFile(filename, contentType, content), INTAKE_ATTACHMENT);
    }

    /** 保存企微审批同步任务下载的附件（REQ-47e72fa4 v1.3），内容只存数据库；返回附件 ID、大小与摘要。 */
    @Transactional
    public StoredAttachment saveWecomApprovalAttachment(Long approvalId, String filename, String contentType,
                                                        byte[] content) {
        StoredFile file = prepareFile(filename, contentType, content);
        return new StoredAttachment(persistFile(approvalId, file, WECOM_APPROVAL_ATTACHMENT), file.fileSize(),
                file.fileSha256());
    }

    /** 删除企微审批同步附件（详情里已不再引用的文件）。ID 指向其他业务或其他审批的附件时不删除。 */
    @Transactional
    public void deleteWecomApprovalAttachment(Long approvalId, Long attachmentId) {
        AttachmentEntity entity = attachmentMapper.findById(attachmentId);
        if (entity != null && WECOM_APPROVAL_ATTACHMENT.equals(entity.getBizType())
                && approvalId.equals(entity.getBizId())) {
            attachmentMapper.deleteById(attachmentId);
        }
    }

    /** 需求单附件（REQ-d4ba7da5）：业务 ID 指向 pm_intake_request 的主键。 */
    public static final String INTAKE_REQUEST_ATTACHMENT = "INTAKE_REQUEST_ATTACHMENT";

    /** 保存需求单的附件，内容只存数据库；个数与大小由需求单服务校验。 */
    @Transactional
    public void saveIntakeRequestFiles(Long requestId, List<MultipartFile> files) {
        storeFiles(requestId, files, INTAKE_REQUEST_ATTACHMENT);
    }

    /** 需求单的附件清单（元数据，不含内容），按入库顺序。 */
    public List<AttachmentEntity> listIntakeRequestFiles(Long requestId) {
        return attachmentMapper.findByBiz(requestId, List.of(INTAKE_REQUEST_ATTACHMENT));
    }

    /** 删除需求单的全部附件（修改后重新提交时先删再存）。 */
    @Transactional
    public void deleteIntakeRequestFiles(Long requestId) {
        attachmentMapper.deleteByBiz(INTAKE_REQUEST_ATTACHMENT, requestId);
    }

    /** 读需求单的一个附件；不是这张需求单的附件按不存在处理，不让人拿别的需求单的附件。 */
    public AttachmentResource loadIntakeRequestFile(Long requestId, Long attachmentId) {
        AttachmentEntity entity = attachmentMapper.findById(attachmentId);
        if (entity == null || !INTAKE_REQUEST_ATTACHMENT.equals(entity.getBizType())
                || !requestId.equals(entity.getBizId())) {
            throw new IllegalArgumentException("需求单附件不存在");
        }
        return loadAsResource(attachmentId);
    }

    /** 把需求单的附件逐个复制成需求的附件（立项审批通过、自动收录时用）。 */
    @Transactional
    public void copyIntakeRequestFilesToIntake(Long requestId, Long intakeId) {
        for (AttachmentEntity entity : attachmentMapper.findByBizWithContent(requestId,
                List.of(INTAKE_REQUEST_ATTACHMENT))) {
            persistFile(intakeId, new StoredFile(entity.getFileName(), entity.getContentType(),
                    entity.getFileContent(), entity.getFileSize(), entity.getFileSha256()), INTAKE_ATTACHMENT);
        }
    }

    private Long persistFile(Long bizId, StoredFile storedFile, String bizType) {
        AttachmentEntity entity = new AttachmentEntity();
        entity.setBizType(bizType);
        entity.setBizId(bizId);
        entity.setFileName(storedFile.fileName());
        entity.setStoragePath(null);
        entity.setContentType(storedFile.contentType());
        entity.setFileContent(storedFile.fileContent());
        entity.setFileSize(storedFile.fileSize());
        entity.setFileSha256(storedFile.fileSha256());
        attachmentMapper.insert(entity);
        return entity.getId();
    }

    private StoredFile readFile(MultipartFile file) {
        try {
            return prepareFile(file.getOriginalFilename(), file.getContentType(), file.getBytes());
        } catch (IOException ex) {
            throw new IllegalStateException("附件读取失败: " + sanitizeFileName(file.getOriginalFilename()), ex);
        }
    }

    private StoredFile prepareFile(String filename, String contentType, byte[] content) {
        String safeName = sanitizeFileName(filename);
        if (safeName == null || safeName.isBlank()) {
            throw new IllegalArgumentException("附件文件名不能为空");
        }
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("附件文件不能为空");
        }
        return new StoredFile(safeName, trimToNull(contentType), content, (long) content.length, sha256(content));
    }

    private byte[] resolveFileContent(AttachmentEntity entity) {
        byte[] databaseContent = entity.getFileContent();
        if (databaseContent != null) {
            return databaseContent;
        }
        String storagePath = trimToNull(entity.getStoragePath());
        if (storagePath == null) {
            throw new IllegalArgumentException("附件文件不存在");
        }
        Path path = Path.of(storagePath);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("附件文件不存在");
        }
        try {
            return Files.readAllBytes(path);
        } catch (IOException ex) {
            throw new IllegalStateException("附件文件读取失败", ex);
        }
    }

    private void validateIntegrity(AttachmentEntity entity, byte[] content) {
        if (entity.getFileSize() != null && entity.getFileSize() != content.length) {
            throw new IllegalStateException("附件内容完整性校验失败");
        }
        String expectedSha256 = trimToNull(entity.getFileSha256());
        if (expectedSha256 != null && !expectedSha256.equalsIgnoreCase(sha256(content))) {
            throw new IllegalStateException("附件内容完整性校验失败");
        }
    }

    public static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", ex);
        }
    }

    private void deletePhysicalFile(String storagePath) {
        String normalized = trimToNull(storagePath);
        if (normalized == null) {
            return;
        }
        try {
            Files.deleteIfExists(Path.of(normalized));
        } catch (IOException ex) {
            throw new IllegalStateException("附件文件删除失败", ex);
        }
    }

    private AttachmentResponse toResponse(AttachmentEntity entity) {
        String category = switch (entity.getBizType()) {
            case INTAKE_SCREENSHOT, INTAKE_TODO_SCREENSHOT -> "截图";
            case INTAKE_DELIVERY_FILE -> "数据文件";
            default -> "附件";
        };
        return new AttachmentResponse(
                entity.getId(),
                category,
                entity.getFileName(),
                entity.getContentType(),
                "/api/attachments/" + entity.getId() + "/download",
                isPreviewable(entity.getFileName(), entity.getContentType()),
                entity.getCreatedAt()
        );
    }

    private boolean isPreviewable(String fileName, String contentType) {
        String normalizedContentType = contentType == null ? "" : contentType.toLowerCase();
        if (normalizedContentType.startsWith("image/") || normalizedContentType.equals("application/pdf")) {
            return true;
        }
        String normalizedFileName = fileName == null ? "" : fileName.toLowerCase();
        return normalizedFileName.endsWith(".png")
                || normalizedFileName.endsWith(".jpg")
                || normalizedFileName.endsWith(".jpeg")
                || normalizedFileName.endsWith(".gif")
                || normalizedFileName.endsWith(".webp")
                || normalizedFileName.endsWith(".bmp")
                || normalizedFileName.endsWith(".svg")
                || normalizedFileName.endsWith(".pdf");
    }

    private String sanitizeFileName(String value) {
        if (value == null) {
            return null;
        }
        return value.replace("\\", "_").replace("/", "_").trim();
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public record AttachmentDigest(Long id, String fileName, Long fileSize, String fileSha256) {
    }

    /** 刚入库的附件：主键、字节数与 SHA-256。 */
    public record StoredAttachment(Long id, Long fileSize, String fileSha256) {
    }

    public record AttachmentResource(AttachmentEntity entity, Resource resource) {
    }

    public record AttachmentReplaceResult(AttachmentResponse before, AttachmentResponse after) {
    }

    public record AttachmentFileContext(Long id,
                                        String category,
                                        String fileName,
                                        String storagePath,
                                        String contentType,
                                        byte[] fileContent,
                                        Long fileSize,
                                        String fileSha256) {

        public AttachmentFileContext(Long id,
                                     String category,
                                     String fileName,
                                     String storagePath,
                                     String contentType) {
            this(id, category, fileName, storagePath, contentType, null, null, null);
        }
    }

    private record StoredFile(String fileName,
                              String contentType,
                              byte[] fileContent,
                              Long fileSize,
                              String fileSha256) {
    }
}
