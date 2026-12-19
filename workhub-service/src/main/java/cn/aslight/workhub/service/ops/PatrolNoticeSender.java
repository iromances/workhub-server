package cn.aslight.workhub.service.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.service.notification.NotificationService;

import java.util.Collection;
import java.util.List;

/**
 * REQ-8537152e 巡检通报发送：站内信逐个收件人发送，企微发机器人。
 * 任一渠道、任一收件人失败只记日志，不影响其他渠道，也不向调用方抛出；结果供审计使用。
 */
@Service
public class PatrolNoticeSender {
    private static final Logger log = LoggerFactory.getLogger(PatrolNoticeSender.class);
    /** 站内信类型；与 AGENT_PATROL、ITERATION_TICKET 并列，平台不对类型做登记。 */
    static final String NOTIFICATION_TYPE = "PATROL_NOTICE";

    /** 站内信实际送达的收件人数，与企微发送结果（SENT、FAILED、SKIPPED）。 */
    public record Outcome(int inboxRecipients, String wecom) {
    }

    private final NotificationService notifications;
    private final WecomRobotMessageSender wecom;

    public PatrolNoticeSender(NotificationService notifications, WecomRobotMessageSender wecom) {
        this.notifications = notifications;
        this.wecom = wecom;
    }

    /** 按渠道发送同一条通报；渠道外的收件人为空时站内信计 0。 */
    public Outcome send(String title, String content, List<String> recipients, Collection<String> channels,
                        String businessLineCode, String environmentCode, String dedupeKey) {
        int inbox = 0;
        if (channels.contains("INBOX")) {
            for (String recipient : recipients) {
                try {
                    notifications.createSystemNotification(recipient, NOTIFICATION_TYPE, title, content,
                            businessLineCode, environmentCode, dedupeKey);
                    inbox++;
                } catch (RuntimeException ex) {
                    log.warn("Patrol notice inbox send failed. recipient={}, reason={}", recipient, ex.getMessage());
                }
            }
        }
        String wecomOutcome = channels.contains("WECOM") ? sendWecom(null, title, content) : "SKIPPED";
        return new Outcome(inbox, wecomOutcome);
    }

    /** 企微机器人：webhookUrl 为空时发系统级机器人（系统配置 wecom.agent.webhook）；未配置或失败只返回结果，不抛出。 */
    public String sendWecom(String webhookUrl, String title, String content) {
        String text = "## " + title + "\n" + content;
        try {
            WecomRobotSendResult result = webhookUrl == null || webhookUrl.isBlank()
                    ? wecom.send(text) : wecom.sendTo(webhookUrl, text);
            return result.sent() ? "SENT" : "FAILED";
        } catch (RuntimeException ex) {
            log.warn("Patrol notice wecom send failed. reason={}", ex.getMessage());
            return "FAILED";
        }
    }
}
