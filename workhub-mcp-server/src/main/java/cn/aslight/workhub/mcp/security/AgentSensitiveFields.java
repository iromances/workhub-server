package cn.aslight.workhub.mcp.security;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.aslight.workhub.mcp.security.SensitiveDataMasker.SensitiveType;
import static cn.aslight.workhub.mcp.security.SensitiveDataMasker.SensitiveType.*;

/** 员工查询专用。保费分期的注解字段、合同经办人、支付绑卡及入账字段均有蛇形和驼峰两种写法。 */
public final class AgentSensitiveFields {
    private static final SensitiveDataMasker BASE = new SensitiveDataMasker();
    private static final Pattern SEPARATORS = Pattern.compile("[\\s_.-]+");
    private static final Pattern CONFIDENTIAL = Pattern.compile(
            "cipher|digest|password|passwd|secret|token|privatekey|apikey|accesskey|authorization|credential|webhook|"
            + "cookie|encryptedvalue|plainvalue|signature|sessionid|verifycode|headers|验证码|密码|密钥|令牌|密文|摘要|身份证照片|证件照");
    private static final Pattern FREE_TEXT = Pattern.compile(
            "remark|comment|description|memo|postscript|留言|备注|附言|错误信息|失败原因|错误描述|补充说明");
    private static final Pattern MESSAGE = Pattern.compile("(?:msg|message|reason|desc|notes?|说明|描述)$");
    private static final Pattern DOCUMENT = Pattern.compile(
            "(?:req|resp|request|response|res|notify|callback|return)(?:data|msg|body|content|params?|json|text)$");
    private static final Set<String> PERSON = Set.of("name", "namepic", "acctname", "accountname", "payeraccountname",
            "agentname", "companycontact", "companylegalname", "legalname", "legalrepresentative", "linkman", "bankaccountname",
            "contactsname", "customername", "realname", "fullname", "username", "contactname", "holdername",
            "borrowername", "payeeaccountname", "cardholder", "acctholder", "contactperson", "companycontactperson", "debtor",
            "经办人", "户名", "开户名", "法人姓名", "法定代表人", "客户姓名", "收款人", "付款人", "持卡人");
    private static final Set<String> IDENTITY = Set.of("identno", "idnum", "idnumber", "idno", "certno",
            "certnopic", "legalidcardno", "legalidentno", "agentidentno", "companylegalcertno", "idcardno",
            "identityno", "identitynumber", "certificateno", "credentialno", "经办人证件号", "证件号码");
    private static final Set<String> BANK = Set.of("bankcard", "bankcardno", "bankaccountnum", "acctno",
            "cardno", "cardnumber", "accountno", "accountnumber", "payeraccountno", "payeeaccountno", "卡号", "银行账户");

    private AgentSensitiveFields() {}

    static String key(String field) {
        return field == null ? "" : SEPARATORS.matcher(Normalizer.normalize(field, Normalizer.Form.NFKC))
                .replaceAll("").toLowerCase(Locale.ROOT);
    }

    static boolean freeText(String key) {
        return FREE_TEXT.matcher(key).find() || "error".equals(key)
                || MESSAGE.matcher(key).find() && !DOCUMENT.matcher(key).find();
    }

    static boolean document(String key) {
        return key.contains("payload") || key.endsWith("json") || key.endsWith("body")
                || key.endsWith("request") || key.endsWith("response") || key.contains("报文")
                || key.equals("content") || key.equals("header") || key.endsWith("url") || DOCUMENT.matcher(key).find();
    }

    static SensitiveType type(String field) {
        String key = key(field);
        if (key.endsWith("masked")) key = key.substring(0, key.length() - 6);
        if (key.endsWith("hash") || CONFIDENTIAL.matcher(key).find() || Set.of("pwd", "pin", "cvv", "cvv2", "cvn2",
                "idfront", "idback", "filecontent", "verificationcode", "securitycode", "smscode", "otp").contains(key)) {
            return SECRET;
        }
        if (IDENTITY.contains(key)) return ID_CARD;
        if (PERSON.contains(key)) return PERSON_NAME;
        if (BANK.contains(key)) return BANK_CARD;
        if (key.equals("bankcardphone") || key.endsWith("mobile") || key.endsWith("phone")
                || key.equals("tel") || key.endsWith("手机号") || key.endsWith("电话")) return MOBILE;
        return BASE.classify(field, field);
    }

    /** 动态加密字典在业务侧维护。同一结果出现未知字段的加密衍生列时，连原字段一起隐藏。 */
    public static Set<String> companionKeys(Iterable<String> names) {
        Set<String> protectedKeys = new HashSet<>();
        for (String name : names) {
            String key = key(name);
            if (key.endsWith("cipher") || key.endsWith("digest") || key.endsWith("masked")) {
                if (key.length() > 6) protectedKeys.add(key.substring(0, key.length() - 6));
            } else if (key.endsWith("hash") && key.length() > 4) {
                protectedKeys.add(key.substring(0, key.length() - 4));
            }
        }
        return protectedKeys;
    }

    public static boolean unknownCompanion(String name, Set<String> keys) {
        return !keys.isEmpty() && keys.contains(key(name)) && type(name) == NONE;
    }

    /** 即使清单误配也不允许投影凭据、密文、摘要、原始备注或已知个人字段。 */
    public static boolean permittedProjection(String column) {
        String key = key(column);
        if (freeText(key) || document(key)) return false;
        return key.endsWith("masked") ? projectionPattern(column) != null : type(column) == NONE;
    }

    /** 受限视图的展示列须符合已批准的四种掩码。SQL 只使用这些固定模式，不能由请求或配置提供正则。 */
    public static String projectionPattern(String column) {
        if (!key(column).endsWith("masked")) return null;
        return switch (type(column)) {
            case PERSON_NAME -> "^[一-龥A-Za-z][*]{1,32}$";
            case MOBILE -> "^1[3-9][0-9][*]{4}[0-9]{4}$";
            case ID_CARD -> "^[0-9]{3}[*]{8,11}[0-9]{3}[0-9Xx]$";
            case BANK_CARD -> "^[*]{8,15}[0-9]{4}$";
            default -> null;
        };
    }
}
