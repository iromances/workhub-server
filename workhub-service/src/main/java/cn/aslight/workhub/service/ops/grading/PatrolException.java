package cn.aslight.workhub.service.ops.grading;

/** 业务冲突与资源隐藏分别映射到 HTTP 409、404。 */
public class PatrolException extends RuntimeException {
    private final int status;

    private PatrolException(int status, String message) {
        super(message);
        this.status = status;
    }
    public int status() { return status; }
    public static PatrolException missing() { return new PatrolException(404, "处置或来源不存在"); }
    public static PatrolException conflict(String message) { return new PatrolException(409, message); }
}
