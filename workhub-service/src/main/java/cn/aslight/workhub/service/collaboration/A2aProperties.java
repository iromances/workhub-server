package cn.aslight.workhub.service.collaboration;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * REQ-79894896：A2A 对外入口与出站目的地的配置，含 Design §3.1 的两个开关。
 * 两个开关默认关闭，与协作开关分开放置，不改 {@link CollaborationSwitches} 的构造器。
 * 来源地址白名单留空时不限制；出站目的地白名单留空时只允许回环地址。白名单在启动时解析，写错直接阻止启动，不等到请求期才失败。
 */
@Component
public class A2aProperties {
    /** 环境变量优先于配置文件里的同名项；留空时按请求的协议、主机和端口拼接。 */
    public static final String PUBLIC_BASE_URL_ENV = "WORKHUB_A2A_PUBLIC_BASE_URL";
    public static final int MIN_TASK_TIMEOUT_SECONDS = 60;

    private final String configuredBaseUrl;
    private final List<Network> networks;
    private final List<Network> hostNetworks;
    private final Set<String> hostNames;
    private final int entryConcurrency;
    private final int maxBlockingWaits;
    private final long taskTimeoutSeconds;
    private final boolean a2aPublic;
    private final boolean a2aDelegation;

    @Autowired
    public A2aProperties(
            @Value("${workhub.a2a.public-base-url:}") String publicBaseUrl,
            @Value("${workhub.a2a.allowed-networks:}") String allowedNetworks,
            @Value("${workhub.a2a.entry-concurrency:20}") int entryConcurrency,
            @Value("${workhub.a2a.max-blocking-waits:20}") int maxBlockingWaits,
            @Value("${workhub.a2a.task-timeout-seconds:1800}") long taskTimeoutSeconds,
            @Value("${workhub.collaboration.a2a.allowed-hosts:}") String allowedHosts,
            @Value("${workhub.collaboration.a2aPublic:false}") boolean a2aPublic,
            @Value("${workhub.collaboration.a2aDelegation:false}") boolean a2aDelegation) {
        this(publicBaseUrl, allowedNetworks, entryConcurrency, maxBlockingWaits, taskTimeoutSeconds, allowedHosts, a2aPublic,
                a2aDelegation, System.getenv(PUBLIC_BASE_URL_ENV));
    }

    /** 环境变量的取值由调用方给出，便于验证「环境变量优先于配置」。 */
    A2aProperties(String publicBaseUrl, String allowedNetworks, int entryConcurrency, int maxBlockingWaits,
                  long taskTimeoutSeconds, String allowedHosts, boolean a2aPublic, boolean a2aDelegation, String environmentBaseUrl) {
        if (entryConcurrency < 1) throw new IllegalArgumentException("workhub.a2a.entry-concurrency 须大于 0");
        if (maxBlockingWaits < 0) throw new IllegalArgumentException("workhub.a2a.max-blocking-waits 不能为负");
        if (taskTimeoutSeconds < MIN_TASK_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("workhub.a2a.task-timeout-seconds 不能小于 " + MIN_TASK_TIMEOUT_SECONDS);
        }
        this.entryConcurrency = entryConcurrency;
        this.maxBlockingWaits = maxBlockingWaits;
        this.taskTimeoutSeconds = taskTimeoutSeconds;
        this.a2aPublic = a2aPublic;
        this.a2aDelegation = a2aDelegation;
        configuredBaseUrl = normalizeBaseUrl(environmentBaseUrl != null && !environmentBaseUrl.isBlank() ? environmentBaseUrl : publicBaseUrl);
        networks = parseNetworks(allowedNetworks, "workhub.a2a.allowed-networks");
        hostNetworks = new ArrayList<>();
        hostNames = new LinkedHashSet<>();
        for (String entry : split(allowedHosts)) {
            if (entry.matches("[A-Za-z0-9.-]+") && !entry.matches("\\d{1,3}(\\.\\d{1,3}){3}") && entry.indexOf(':') < 0) {
                hostNames.add(entry.toLowerCase(Locale.ROOT));
            } else {
                hostNetworks.add(network(entry, "workhub.collaboration.a2a.allowed-hosts"));
            }
        }
    }

    /** 对外入口只在 a2aPublic 与协作、A2A 三个开关都打开时提供；关闭时 /a2a/** 返回 404。 */
    public boolean a2aPublicOpen(CollaborationSwitches switches) { return a2aPublic && switches.enabled() && switches.a2a(); }

    /** 数字员工委派只在 a2aDelegation 与协作、A2A 三个开关都打开时允许。 */
    public boolean a2aDelegationOpen(CollaborationSwitches switches) {
        return a2aDelegation && switches.enabled() && switches.a2a();
    }

    /** 对外入口合计同时处理的请求数上限。 */
    public int entryConcurrency() { return entryConcurrency; }

    /** 同时阻塞等待的请求数上限，超出时立即返回。 */
    public int maxBlockingWaits() { return maxBlockingWaits; }

    /** 入站任务从受理到结束的时限。 */
    public long taskTimeoutSeconds() { return taskTimeoutSeconds; }

    /** 配置或环境变量给出的对外地址前缀；没有配置时为空。 */
    public String configuredBaseUrl() { return configuredBaseUrl; }

    /** 入口是否允许非回环的对端地址：与对外入口同一个开关，关闭时出站仍只接受回环地址。 */
    public boolean nonLoopbackPeers(CollaborationSwitches switches) { return a2aPublicOpen(switches); }

    /** 对外地址：配置值优先，其次取请求的协议、主机和端口。不读取转发头，网关后的地址由配置给出。 */
    public String baseUrl(HttpServletRequest request) {
        if (configuredBaseUrl != null) return configuredBaseUrl;
        if (request == null) return "http://127.0.0.1:8080";
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443) || port <= 0;
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    /** 来源地址是否放行：白名单留空不限制；回环地址始终放行。 */
    public boolean allowsSource(String remoteAddress) {
        byte[] raw = literalOrNull(remoteAddress);
        if (raw == null) return networks.isEmpty();
        return networks.isEmpty() || loopback(raw) || networks.stream().anyMatch(network -> network.contains(raw));
    }

    /** 出站目的地是否放行：留空时只允许回环地址；名称须逐个列出，网段只匹配地址字面量。 */
    public boolean allowsHost(String host) {
        if (host == null || host.isBlank()) return false;
        if ("localhost".equalsIgnoreCase(host)) return true;
        byte[] raw = literalOrNull(host);
        if (raw == null) return hostNames.contains(host.toLowerCase(Locale.ROOT));
        return loopback(raw) || hostNetworks.stream().anyMatch(network -> network.contains(raw));
    }

    private static String normalizeBaseUrl(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.strip();
        boolean http = trimmed.startsWith("http://");
        if (!http && !trimmed.startsWith("https://")) {
            throw new IllegalArgumentException("workhub.a2a.public-base-url 须以 http:// 或 https:// 开头");
        }
        String rest = trimmed.substring(http ? 7 : 8);
        if (rest.isBlank() || rest.indexOf('?') >= 0 || rest.indexOf('#') >= 0 || rest.indexOf('/') == 0
                || rest.startsWith("[") != (rest.indexOf(']') > 0)) {
            throw new IllegalArgumentException("workhub.a2a.public-base-url 须带主机名，且不含查询串");
        }
        return trimmed.replaceAll("/+$", "");
    }

    private static List<Network> parseNetworks(String csv, String key) {
        List<Network> result = new ArrayList<>();
        for (String entry : split(csv)) result.add(network(entry, key));
        return List.copyOf(result);
    }

    private static Network network(String entry, String key) {
        try {
            return Network.parse(entry);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(key + " 含无法解析的条目 " + entry + "：" + ex.getMessage(), ex);
        }
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::strip).filter(entry -> !entry.isEmpty()).toList();
    }

    static boolean loopback(byte[] raw) {
        if (raw.length == 4) return (raw[0] & 0xFF) == 127;
        for (int i = 0; i < 15; i++) if (raw[i] != 0) return false;
        return raw[15] == 1;
    }

    /** 只接受地址字面量，不做名称解析。IPv4 映射的 IPv6 地址折算成 IPv4。 */
    static byte[] literalOrNull(String text) {
        if (text == null || text.isBlank()) return null;
        String value = text.strip();
        if (value.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            byte[] raw = new byte[4];
            String[] parts = value.split("\\.");
            for (int i = 0; i < 4; i++) {
                int octet = Integer.parseInt(parts[i]);
                if (octet > 255) return null;
                raw[i] = (byte) octet;
            }
            return raw;
        }
        if (value.indexOf(':') >= 0 && value.matches("[0-9a-fA-F:.]+")) {
            try {
                byte[] raw = InetAddress.getByName(value).getAddress();
                boolean mapped = raw.length == 16;
                for (int i = 0; mapped && i < 10; i++) mapped = raw[i] == 0;
                if (mapped && (raw[10] | raw[11]) == 0 && (raw[12] & 0xFF) == 0xFF && (raw[13] & 0xFF) == 0xFF) {
                    return Arrays.copyOfRange(raw, 12, 16);
                }
                return raw;
            } catch (UnknownHostException ex) {
                return null;
            }
        }
        return null;
    }

    /** 一段地址与前缀长度。 */
    record Network(byte[] address, int prefix) {
        static Network parse(String entry) {
            String[] parts = entry.strip().split("/", -1);
            if (parts.length > 2 || parts[0].isBlank()) throw new IllegalArgumentException("应为地址或地址/前缀长度");
            byte[] raw = literalOrNull(parts[0]);
            if (raw == null) throw new IllegalArgumentException("不是 IP 地址字面量");
            int bits = raw.length * 8;
            int prefix = bits;
            if (parts.length == 2) {
                try {
                    prefix = Integer.parseInt(parts[1]);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("前缀长度须是整数");
                }
            }
            if (prefix < 0 || prefix > bits) throw new IllegalArgumentException("前缀长度超出范围");
            return new Network(raw, prefix);
        }

        boolean contains(byte[] other) {
            if (other.length != address.length) return false;
            int whole = prefix / 8;
            int rest = prefix % 8;
            for (int i = 0; i < whole; i++) if (other[i] != address[i]) return false;
            return rest == 0 || ((other[whole] ^ address[whole]) & (0xFF << (8 - rest))) == 0;
        }

        @Override public String toString() {
            try {
                return InetAddress.getByAddress(address).getHostAddress() + "/" + prefix;
            } catch (UnknownHostException ex) {
                return prefix + "-bit network";
            }
        }
    }
}
