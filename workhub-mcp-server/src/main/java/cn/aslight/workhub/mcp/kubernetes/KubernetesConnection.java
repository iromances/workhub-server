package cn.aslight.workhub.mcp.kubernetes;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;

/**
 * 一次 K8s 诊断使用的连接。地址必须是 HTTPS 基础地址（Rancher 代理或 kube-apiserver），
 * 令牌由服务端解密后只在本次调用内存在，不进入目录、页面、审计和模型。
 */
public record KubernetesConnection(String apiBaseUrl, String caCertPem, String token) {
    public KubernetesConnection {
        apiBaseUrl = normalizeBaseUrl(apiBaseUrl);
        if (token == null || token.isBlank() || token.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("K8s 访问令牌缺失或非法");
        }
    }

    /** 基础地址规则：HTTPS、有主机、不带查询串、片段和用户信息，路径段不含相对跳转；去掉末尾斜杠。 */
    public static String normalizeBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("K8s API 地址不能为空");
        }
        String trimmed = value.trim().replaceAll("/+$", "");
        if (trimmed.length() > 512 || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("K8s API 地址非法");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("K8s API 地址非法");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        boolean validPath = path.isEmpty() || ("/".equals(path) || path.matches("(/[A-Za-z0-9_.~-]+)+/?"));
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawUserInfo() != null || !validPath
                || Arrays.stream(path.split("/")).anyMatch(part -> part.equals("..") || part.equals("."))) {
            throw new IllegalArgumentException("K8s API 地址必须是 HTTPS 基础地址，不带查询串、片段或用户信息");
        }
        // URI.create 对大写协议返回的 getScheme() 保留原大小写，这里统一成小写便于比较
        int schemeEnd = trimmed.indexOf("://");
        return schemeEnd > 0 ? trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT) + trimmed.substring(schemeEnd) : trimmed;
    }
}
