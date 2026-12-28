package cn.aslight.workhub.mcp.kubernetes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KubernetesConnectionTest {

    @Test
    void acceptsHttpsBaseAddressesAndNormalizesSchemeAndTrailingSlashes() {
        // 只统一协议的大小写并去掉末尾斜杠；主机名大小写不敏感，按填写原样保存
        assertEquals("https://Rancher.example.com:30443/k8s/clusters/c-1",
                KubernetesConnection.normalizeBaseUrl("HTTPS://Rancher.example.com:30443/k8s/clusters/c-1/"));
        assertEquals("https://10.10.116.202:6443", KubernetesConnection.normalizeBaseUrl(" https://10.10.116.202:6443/// "));
        assertEquals("https://kube.example.com", KubernetesConnection.normalizeBaseUrl("https://kube.example.com/"));
        KubernetesConnection connection = new KubernetesConnection("https://kube.example.com/", "pem", "token");
        assertEquals("https://kube.example.com", connection.apiBaseUrl());
        assertEquals("pem", connection.caCertPem());
        assertEquals("token", connection.token());
    }

    @Test
    void rejectsAddressesThatAreNotAPlainHttpsEntryPoint() {
        for (String value : new String[]{null, "", "   ",
                "http://rancher.example.com",
                "http://localhost:8080",
                "https:///k8s/clusters/c-1",
                "https://user:pass@rancher.example.com",
                "https://rancher.example.com?token=abc",
                "https://rancher.example.com/#/clusters",
                "https://rancher.example.com/k8s/../admin",
                "https://rancher.example.com/k8s/clusters/c 1",
                "https://rancher.example.com/\r\nX-Injected: 1",
                "https://" + "a".repeat(600) + ".example.com",
                "ftp://rancher.example.com"}) {
            assertThrows(IllegalArgumentException.class, () -> KubernetesConnection.normalizeBaseUrl(value), String.valueOf(value));
        }
    }

    @Test
    void requiresACleanToken() {
        assertThrows(IllegalArgumentException.class, () -> new KubernetesConnection("https://kube.example.com", null, null));
        assertThrows(IllegalArgumentException.class, () -> new KubernetesConnection("https://kube.example.com", null, "  "));
        assertThrows(IllegalArgumentException.class,
                () -> new KubernetesConnection("https://kube.example.com", null, "token\r\nX-Injected: 1"));
        assertEquals("token", new KubernetesConnection("https://kube.example.com", null, "token").token());
    }
}
