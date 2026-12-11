package cn.aslight.workhub.service.runtime;

/** 子 JVM 探针：在给定的环境变量名下调用 HostTools 的公开入口，把结果或异常文案写到标准输出。 */
public class HostToolsProbe {
    public static void main(String[] args) {
        try {
            System.out.println(switch (args[0]) {
                case "executable" -> HostTools.executable(args[1]);
                case "git" -> HostTools.git();
                case "environment" -> HostTools.environment(args[1], args[2]);
                default -> throw new IllegalArgumentException("未知的探针操作: " + args[0]);
            });
        } catch (RuntimeException ex) {
            System.out.println("FAIL " + ex.getMessage());
        }
    }
}
