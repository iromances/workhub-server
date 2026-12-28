package cn.aslight.workhub.service.collaboration;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-79894896：A2A 对外入口的配置项与两个开关。默认关闭；白名单留空时来源不限制、出站只许回环；写错在启动时失败。 */
class A2aPropertiesTest {
    private static final CollaborationSwitches OFF = new CollaborationSwitches(false, false, false, false, false);
    private static final CollaborationSwitches COLLAB = new CollaborationSwitches(true, false, false, true, false);

    private static A2aProperties of(String baseUrl, String networks, String hosts, boolean publicEntry, boolean delegation) {
        return new A2aProperties(baseUrl, networks, 20, 20, 1800, hosts, publicEntry, delegation, null);
    }

    @Test
    void defaultsAreClosedAndDoNotRestrictSources() {
        var properties = new A2aProperties("", "", 20, 20, 1800, "", false, false, null);
        assertEquals(20, properties.entryConcurrency());
        assertEquals(20, properties.maxBlockingWaits());
        assertEquals(1800, properties.taskTimeoutSeconds());
        assertNull(properties.configuredBaseUrl());
        assertFalse(properties.a2aPublicOpen(COLLAB), "a2aPublic 默认关闭");
        assertFalse(properties.a2aDelegationOpen(COLLAB), "a2aDelegation 默认关闭");
        // 留空不限制来源；出站留空时只允许回环地址。
        assertTrue(properties.allowsSource("10.0.0.8"));
        assertTrue(properties.allowsSource(null));
        assertTrue(properties.allowsHost("127.0.0.1"));
        assertTrue(properties.allowsHost("::1"));
        assertTrue(properties.allowsHost("localhost"));
        assertFalse(properties.allowsHost("10.0.0.8"));
        assertFalse(properties.allowsHost("a2a.internal"));
        assertFalse(properties.allowsHost(""));
    }

    @Test
    void bothSwitchesNeedTheCollaborationAndA2aSwitches() {
        var on = of("", "", "", true, true);
        assertFalse(on.a2aPublicOpen(OFF), "协作未启用时入口不打开");
        assertFalse(on.a2aDelegationOpen(OFF));
        assertTrue(on.a2aPublicOpen(COLLAB));
        assertTrue(on.a2aDelegationOpen(COLLAB));
        assertTrue(on.nonLoopbackPeers(COLLAB));
        var onlyPublic = of("", "", "", true, false);
        assertTrue(onlyPublic.a2aPublicOpen(COLLAB));
        assertFalse(onlyPublic.a2aDelegationOpen(COLLAB));
    }

    @Test
    void baseUrlPrefersTheEnvironmentThenConfigurationThenTheRequest() {
        var request = new MockHttpServletRequest();
        request.setScheme("http");
        request.setServerName("10.0.0.5");
        request.setServerPort(9090);
        assertEquals("http://10.0.0.5:9090", of("", "", "", false, false).baseUrl(request));
        assertEquals("http://10.0.0.8:8080", of("http://10.0.0.8:8080/", "", "", false, false).baseUrl(request));
        assertEquals("https://a2a.example.internal/workhub",
                new A2aProperties("http://10.0.0.8:8080", "", 20, 20, 1800, "", false, false, "https://a2a.example.internal/workhub/")
                        .baseUrl(request));
        assertEquals("http://127.0.0.1:8080", of("", "", "", false, false).baseUrl(null));
        request.setScheme("https");
        request.setServerPort(443);
        assertEquals("https://10.0.0.5", of("", "", "", false, false).baseUrl(request));
    }

    @Test
    void sourceAllowlistAdmitsListedNetworksAndAlwaysLoopback() {
        var properties = of("", "10.0.0.0/24, 192.168.1.7", "", false, false);
        assertTrue(properties.allowsSource("10.0.0.8"));
        assertTrue(properties.allowsSource("192.168.1.7"));
        assertTrue(properties.allowsSource("127.0.0.1"));
        assertFalse(properties.allowsSource("10.0.1.8"));
        assertFalse(properties.allowsSource("192.168.1.8"));
        // 地址解析不了（例如带端口）时按白名单是否为空处理。
        assertFalse(properties.allowsSource("unknown"));
    }

    @Test
    void hostAllowlistTakesNamesExactlyAndRangesForAddressLiterals() {
        var properties = of("", "", "a2a.internal,10.1.0.0/16,::1/128", false, false);
        assertTrue(properties.allowsHost("a2a.internal"));
        assertTrue(properties.allowsHost("A2A.Internal"));
        assertTrue(properties.allowsHost("10.1.2.3"));
        assertTrue(properties.allowsHost("127.0.0.1"), "回环始终放行");
        assertFalse(properties.allowsHost("other.internal"));
        assertFalse(properties.allowsHost("10.2.2.3"));
        assertFalse(properties.allowsHost("10.1.2.3:8080"), "带端口的不是主机名");
    }

    @Test
    void invalidLimitsAndAllowlistsFailAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new A2aProperties("", "", 0, 20, 1800, "", false, false, null));
        assertThrows(IllegalArgumentException.class, () -> new A2aProperties("", "", 20, -1, 1800, "", false, false, null));
        assertThrows(IllegalArgumentException.class, () -> new A2aProperties("", "", 20, 20, 59, "", false, false, null));
        assertThrows(IllegalArgumentException.class, () -> of("", "10.0.0.0/33", "", false, false), "前缀长度超范围");
        assertThrows(IllegalArgumentException.class, () -> of("", "10.0.0.0/x", "", false, false), "前缀长度不是整数");
        assertThrows(IllegalArgumentException.class, () -> of("", "10.0.0.256", "", false, false), "不是地址字面量");
        assertThrows(IllegalArgumentException.class, () -> of("", "", "bad host!", false, false), "主机名含非法字符");
        assertThrows(IllegalArgumentException.class, () -> of("", "", "fe80::1%en0", false, false), "带区域标识的地址不接受");
        assertThrows(IllegalArgumentException.class, () -> of("ftp://10.0.0.8", "", "", false, false), "协议只能是 http 或 https");
        assertThrows(IllegalArgumentException.class, () -> of("http://", "", "", false, false), "缺主机名");
        assertThrows(IllegalArgumentException.class, () -> of("http://10.0.0.8?x=1", "", "", false, false), "不能带查询串");
    }
}
