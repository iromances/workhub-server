package cn.aslight.workhub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "workhub.ai")
/**
 * Ai 配置属性。
 */
public class AiProperties {

    private String masterKey;
    private final CodexCli codexCli = new CodexCli();
    private final PersonalKey personalKey = new PersonalKey();

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }

    public CodexCli getCodexCli() {
        return codexCli;
    }

    public PersonalKey getPersonalKey() {
        return personalKey;
    }

    /** 个人 AI 密钥开关（REQ-d3447596）：默认关闭。关闭时已登记的密钥不参与解析，登记、替换、删除与验证接口返回未启用。 */
    public static class PersonalKey {

        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

    }

    public static class CodexCli {

        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

    }
}
