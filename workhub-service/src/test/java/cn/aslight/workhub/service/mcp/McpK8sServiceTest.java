package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.dao.mcp.McpK8sClusterMapper;
import cn.aslight.workhub.dao.mcp.McpK8sTargetMapper;
import cn.aslight.workhub.dao.mcp.McpResourceMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.mcp.kubernetes.KubernetesConnection;
import cn.aslight.workhub.mcp.kubernetes.KubernetesDiagnosticService;
import cn.aslight.workhub.model.mcp.McpK8sClusterConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sClusterEntity;
import cn.aslight.workhub.model.mcp.McpK8sClusterResponse;
import cn.aslight.workhub.model.mcp.McpK8sClusterSaveRequest;
import cn.aslight.workhub.model.mcp.McpK8sConnectionTestResponse;
import cn.aslight.workhub.model.mcp.McpK8sProfile;
import cn.aslight.workhub.model.mcp.McpK8sTargetConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sTargetEntity;
import cn.aslight.workhub.model.mcp.McpK8sTargetResponse;
import cn.aslight.workhub.model.mcp.McpK8sTargetSaveRequest;
import cn.aslight.workhub.model.mcp.McpResourceEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpK8sServiceTest {

    /** 一次性的自签证书，私钥已丢弃；只用来确认合法 PEM 能通过校验。 */
    private static final String CA_PEM = """
            -----BEGIN CERTIFICATE-----
            MIICqDCCAZACCQDn+uVm9Tb/5zANBgkqhkiG9w0BAQsFADAWMRQwEgYDVQQDDAtr
            OHMtdGVzdC1jYTAeFw0yNjEyMjUwNTE2NTJaFw0zNjEyMjIwNTE2NTJaMBYxFDAS
            BgNVBAMMC2s4cy10ZXN0LWNhMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKC
            AQEAsQifz+sa4z1AUPOChE7Fl6duHPYMuzQ2BVhS/QIaWQdiq7V7D5tjnf7wUyjo
            ckBRSPkCJm/gdjmarQSwW/ymi3idBm0PMZrYb6if5T5nFLEKcAFoanX/DRMsE3bK
            x+1ZFrUAoenZ4hsPfajpjS3JPgNdoWXegqYjmJGOFbN7G+SETHHgTngCzTI+8jkH
            EAqHtRW/KfnxOsKRNFY2HCYtFqSHXTHdUT/Z50UDqRVmSotN409DyKRQ0Fm1DzfH
            Bc3L2TXTkA88tjGFz1sQSfI1/wpTDoMK7D8N/V6Z7unDzEfzHee5403RjrgjfNau
            yLCSErid2hv5xVCaEirdSsmg4QIDAQABMA0GCSqGSIb3DQEBCwUAA4IBAQBUw5AK
            AhLZniM29ZNZ3OMyHog48XsqQRrf51DIQpSm8Ypb2gWWtmqjwRMWXroO9Nyli7Da
            NutbM2djed5W34m8fupkhShPylZAX8DlER+HG/JAq9SUdDXSNCADKEIhjKCdUyPA
            Hs9/iAHKjQV+0YfimKU5ERGw3jhDmg9/K0XqsTDGfcA6Hkr8VLOhxJtWQUM67Yc+
            gQTPRwqCUmvRQErxFnsYPZliBdhy0/SW6NSXYcNk3efI8PFHmFZNZZvDWIQ7+RtT
            2fWIXqJePe4Hh5HfvbvqbUpjPevwChdmfquFWiB0cqpl/hmZs6xg5GsHyHMJyABF
            oztJ6ls+AjE8s5DS
            -----END CERTIFICATE-----
            """;

    private final McpK8sClusterMapper clusters = mock(McpK8sClusterMapper.class);
    private final McpK8sTargetMapper targets = mock(McpK8sTargetMapper.class);
    private final McpResourceMapper resources = mock(McpResourceMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final SystemAuditService audit = mock(SystemAuditService.class);
    private final KubernetesDiagnosticService diagnostics = mock(KubernetesDiagnosticService.class);
    private final McpCryptoService crypto = new McpCryptoService(properties());
    private final AtomicInteger invalidations = new AtomicInteger();
    private final McpK8sService service = new McpK8sService(clusters, targets, resources, lines, crypto, audit, diagnostics);

    @BeforeEach
    void setUp() {
        service.bindCatalogInvalidator(invalidations::incrementAndGet);
        // 支持环境在库里是大写，与生产数据一致
        when(lines.findByCode("BL000005")).thenReturn(line("BL000005", "智能柜", "TEST,DEV,SIT,PROD"));
        when(lines.findByCode("BL000008")).thenReturn(line("BL000008", "叉车", "SIT,PROD"));
        when(lines.findByCode("BL000009")).thenReturn(line("BL000009", "嘉泰租赁资产保理", "TEST,PROD"));
    }

    // ================= 集群 =================

    @Test
    void createClusterEncryptsTokenAndNeverHandsItBack() {
        AtomicReference<McpK8sClusterEntity> saved = new AtomicReference<>();
        doAnswer(invocation -> {
            McpK8sClusterEntity entity = invocation.getArgument(0);
            entity.setId(1L);
            saved.set(entity);
            return null;
        }).when(clusters).insert(any());
        when(clusters.findById(1L)).thenAnswer(invocation -> saved.get());
        McpK8sClusterSaveRequest request = new McpK8sClusterSaveRequest();
        request.setName("测试 K8s");
        request.setApiBaseUrl("HTTPS://Rancher.example.com:30443/k8s/clusters/c-abc/");
        request.setCaCertPem(CA_PEM);
        request.setToken("plain-read-only-token");

        McpK8sClusterResponse response = service.createCluster(request, "zhangsan", "10.0.0.9");

        // 只统一协议大小写并去掉末尾斜杠；主机名大小写不敏感，按填写原样保存
        assertEquals("https://Rancher.example.com:30443/k8s/clusters/c-abc", saved.get().getApiBaseUrl());
        assertEquals(CA_PEM.strip(), saved.get().getCaCertPem());
        assertTrue(saved.get().getTokenEncrypted().startsWith("mcp:v1:"));
        assertFalse(saved.get().getTokenEncrypted().contains("plain-read-only-token"));
        assertTrue(response.tokenConfigured());
        assertTrue(response.caCertConfigured());
        assertEquals(1, invalidations.get());
        verify(audit).operation(eq("zhangsan"), eq("ops:mcp-resource:create"), eq("CREATE"), eq("MCP_K8S_CLUSTER"),
                eq("1"), isNull(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.9"));
        // 运行时取连接时才解密
        assertEquals("plain-read-only-token", service.connection(1L).token());
    }

    @Test
    void createClusterRejectsInsecureOrBrokenInput() {
        McpK8sClusterSaveRequest request = new McpK8sClusterSaveRequest();
        request.setName("测试 K8s");
        request.setApiBaseUrl("http://rancher.example.com");
        request.setToken("token");
        assertThrows(IllegalArgumentException.class, () -> service.createCluster(request, "zhangsan", null));

        request.setApiBaseUrl("https://user:pass@rancher.example.com");
        assertThrows(IllegalArgumentException.class, () -> service.createCluster(request, "zhangsan", null));

        request.setApiBaseUrl("https://rancher.example.com");
        request.setCaCertPem("-----BEGIN CERTIFICATE-----\nnot-a-certificate\n-----END CERTIFICATE-----");
        assertThrows(IllegalArgumentException.class, () -> service.createCluster(request, "zhangsan", null));

        request.setCaCertPem(null);
        request.setToken("token\nwith-newline");
        assertThrows(IllegalArgumentException.class, () -> service.createCluster(request, "zhangsan", null));

        request.setToken("  ");
        assertThrows(IllegalArgumentException.class, () -> service.createCluster(request, "zhangsan", null));
        verify(clusters, never()).insert(any());
    }

    @Test
    void updateClusterKeepsSavedTokenWhenOmittedAndRejectsDuplicateName() {
        McpK8sClusterEntity existing = cluster(7L, "测试 K8s", "https://rancher.example.com", true);
        when(clusters.findById(7L)).thenReturn(existing);
        when(clusters.update(any())).thenReturn(1);
        McpK8sClusterSaveRequest request = new McpK8sClusterSaveRequest();
        request.setName("测试 K8s");
        request.setApiBaseUrl("https://rancher.example.com/k8s/clusters/c-new");
        request.setToken("  ");

        existing.setCaCertPem(CA_PEM.strip());

        McpK8sClusterResponse response = service.updateCluster(7L, request, "zhangsan", "10.0.0.9");

        assertEquals("https://rancher.example.com/k8s/clusters/c-new", existing.getApiBaseUrl());
        assertEquals("enc-token", existing.getTokenEncrypted());
        // 只改地址不动令牌和 CA；要改成不校验证书必须明确说
        assertEquals(CA_PEM.strip(), existing.getCaCertPem());
        assertEquals("测试 K8s", response.name());
        request.setClearCaCert(true);
        service.updateCluster(7L, request, "zhangsan", "10.0.0.9");
        assertNull(existing.getCaCertPem());
        assertEquals("enc-token", existing.getTokenEncrypted());
        verify(audit, times(2)).operation(eq("zhangsan"), eq("ops:mcp-resource:update"), eq("UPDATE"), eq("MCP_K8S_CLUSTER"),
                eq("7"), anyString(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.9"));

        McpK8sClusterEntity other = cluster(8L, "另一集群", "https://other.example.com", true);
        when(clusters.findByName("另一集群")).thenReturn(other);
        request.setName("另一集群");
        assertThrows(IllegalArgumentException.class, () -> service.updateCluster(7L, request, "zhangsan", null));
    }

    @Test
    void deleteClusterRefusesWhileTargetsStillReferenceIt() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        when(clusters.countTargets(7L)).thenReturn(2);
        assertThrows(IllegalArgumentException.class, () -> service.deleteCluster(7L, "zhangsan", null));
        verify(clusters, never()).deleteById(anyLong());

        when(clusters.countTargets(7L)).thenReturn(0);
        service.deleteCluster(7L, "zhangsan", null);
        verify(clusters).deleteById(7L);
        assertEquals(1, invalidations.get());
    }

    @Test
    void testClusterConnectionReusesSavedTokenAndReportsFailureWithoutExposingIt() {
        McpK8sClusterEntity existing = cluster(7L, "测试 K8s", "https://rancher.example.com", true);
        existing.setTokenEncrypted(crypto.encrypt("saved-secret-token"));
        existing.setCaCertPem(CA_PEM);
        when(clusters.findById(7L)).thenReturn(existing);
        McpK8sClusterConnectionTestRequest request = new McpK8sClusterConnectionTestRequest();
        request.setId(7L);
        request.setApiBaseUrl("https://rancher.example.com");

        when(diagnostics.probe(any())).thenReturn(Map.of("gitVersion", "v1.28.9"));
        McpK8sConnectionTestResponse ok = service.testClusterConnection(request, "zhangsan", "10.0.0.9");
        ArgumentCaptor<KubernetesConnection> connection = ArgumentCaptor.forClass(KubernetesConnection.class);
        verify(diagnostics).probe(connection.capture());
        assertEquals("saved-secret-token", connection.getValue().token());
        assertEquals(CA_PEM.strip(), connection.getValue().caCertPem());
        assertTrue(ok.success());
        assertEquals(List.of("集群版本 v1.28.9"), ok.observations());

        // 失败时只回原因，不回令牌
        when(diagnostics.probe(any())).thenThrow(new IllegalArgumentException("K8s API 请求超时"));
        McpK8sConnectionTestResponse failed = service.testClusterConnection(request, "zhangsan", "10.0.0.9");
        assertFalse(failed.success());
        assertEquals("K8s API 请求超时", failed.message());
        verify(audit).operation(eq("zhangsan"), eq("ops:mcp-resource:update"), eq("TEST_CONNECTION"),
                eq("MCP_K8S_CLUSTER"), eq("7"), isNull(), anyString(), eq("FAILURE"), eq("K8s API 请求超时"),
                eq("10.0.0.9"));
    }

    @Test
    void testClusterConnectionDoesNotSendTheSavedTokenToAnotherAddress() {
        McpK8sClusterEntity existing = cluster(7L, "测试 K8s", "https://rancher.example.com", true);
        existing.setTokenEncrypted(crypto.encrypt("saved-secret-token"));
        when(clusters.findById(7L)).thenReturn(existing);
        McpK8sClusterConnectionTestRequest request = new McpK8sClusterConnectionTestRequest();
        request.setId(7L);
        request.setApiBaseUrl("https://attacker.example.com");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.testClusterConnection(request, "zhangsan", null));
        assertEquals("K8s 访问令牌不能为空", ex.getMessage());
        verify(diagnostics, never()).probe(any());

        // 地址没变（只差末尾斜杠或协议大小写）时才沿用
        request.setApiBaseUrl("HTTPS://rancher.example.com/");
        when(diagnostics.probe(any())).thenReturn(Map.of("gitVersion", "v1.28.9"));
        assertTrue(service.testClusterConnection(request, "zhangsan", null).success());
    }

    @Test
    void testClusterConnectionOfNewClusterRequiresItsOwnToken() {
        McpK8sClusterConnectionTestRequest request = new McpK8sClusterConnectionTestRequest();
        request.setApiBaseUrl("https://rancher.example.com");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.testClusterConnection(request, "zhangsan", null));
        assertEquals("K8s 访问令牌不能为空", ex.getMessage());
        verify(diagnostics, never()).probe(any());
    }

    @Test
    void connectionRefusesDisabledCluster() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", false));
        assertThrows(IllegalArgumentException.class, () -> service.connection(7L));
        verify(diagnostics, never()).probe(any());
    }

    // ================= 目标 =================

    @Test
    void createTargetGeneratesKeyNameAndDefaultProfileAndBindsBusinessLines() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        AtomicReference<McpK8sTargetEntity> saved = new AtomicReference<>();
        doAnswer(invocation -> {
            McpK8sTargetEntity entity = invocation.getArgument(0);
            entity.setId(21L);
            saved.set(entity);
            return null;
        }).when(targets).insert(any());
        when(targets.findById(21L)).thenAnswer(invocation -> saved.get());
        when(targets.findBusinessLineCodes(21L)).thenReturn(List.of("BL000005", "BL000009"));
        McpK8sTargetSaveRequest request = new McpK8sTargetSaveRequest();
        request.setClusterId(7L);
        request.setBusinessLineCodes(List.of("BL000005", " BL000009 ", "", "BL000005"));
        request.setEnvironmentCode("test");
        request.setNamespace("test-ol");
        request.setWorkloads(List.of("ol-gateway", " ol-gateway ", "ol-order-api"));

        McpK8sTargetResponse response = service.createTarget(request, "zhangsan", "10.0.0.9");

        assertEquals("bl000005-test-k8s-test-ol", saved.get().getTargetKey());
        assertEquals("智能柜（BL000005） TEST K8s 目标 test-ol", saved.get().getName());
        assertEquals("TEST", saved.get().getEnvironmentCode());
        assertEquals("[\"ol-gateway\",\"ol-order-api\"]", saved.get().getWorkloadsJson());
        assertEquals("[{\"key\":\"diagnostic\",\"maxLines\":200,\"timeoutSeconds\":10,\"maxBytes\":65536,\"maxEvents\":50}]",
                saved.get().getProfilesJson());
        verify(targets).insertBusinessLineBinding(21L, "BL000005");
        verify(targets).insertBusinessLineBinding(21L, "BL000009");
        assertEquals("bl000005-test-k8s-test-ol", response.targetKey());
        assertEquals(List.of("智能柜（BL000005）", "嘉泰租赁资产保理（BL000009）"), response.businessLineLabels());
        assertEquals("测试 K8s", response.clusterName());
        assertEquals(1, invalidations.get());
        verify(audit).operation(eq("zhangsan"), eq("ops:mcp-resource:create"), eq("CREATE"), eq("MCP_K8S_TARGET"),
                eq("21"), isNull(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.9"));
    }

    @Test
    void targetKeySkipsTakenNamesAndExplicitKeysCannotCollideWithOtherTargetTypes() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        when(targets.countByTargetKey("bl000005-test-k8s-test-ol")).thenReturn(1);
        when(resources.findByTargetKey("bl000005-test-k8s-test-ol-2")).thenReturn(new McpResourceEntity());
        AtomicReference<McpK8sTargetEntity> saved = new AtomicReference<>();
        doAnswer(invocation -> {
            McpK8sTargetEntity entity = invocation.getArgument(0);
            entity.setId(21L);
            saved.set(entity);
            return null;
        }).when(targets).insert(any());
        when(targets.findById(21L)).thenAnswer(invocation -> saved.get());

        service.createTarget(targetRequest(null), "zhangsan", null);
        assertEquals("bl000005-test-k8s-test-ol-3", saved.get().getTargetKey());

        // 数据库、服务器目标占用了同一个 key
        when(resources.findByTargetKey("shared-key")).thenReturn(new McpResourceEntity());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createTarget(targetRequest("Shared-Key"), "zhangsan", null));
        assertEquals("目标 key 已存在：shared-key", ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(targetRequest("Upper_Case"), "zhangsan", null));
    }

    @Test
    void generatedTargetKeyFitsTheColumnOrAsksForAnExplicitOne() {
        String longNamespace = "a".repeat(63);
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        AtomicReference<McpK8sTargetEntity> saved = new AtomicReference<>();
        doAnswer(invocation -> {
            McpK8sTargetEntity entity = invocation.getArgument(0);
            entity.setId(21L);
            saved.set(entity);
            return null;
        }).when(targets).insert(any());
        when(targets.findById(21L)).thenAnswer(invocation -> saved.get());
        McpK8sTargetSaveRequest request = targetRequest(null);
        request.setNamespace(longNamespace);

        service.createTarget(request, "zhangsan", null);

        assertEquals("bl000005-test-k8s-" + longNamespace, saved.get().getTargetKey());
        assertTrue(saved.get().getTargetKey().length() <= 128);

        // 业务线没登记支持环境时放行任意环境编码，此时组合起来会超长
        when(lines.findByCode("BL000005")).thenReturn(line("BL000005", "智能柜", null));
        request.setEnvironmentCode("e".repeat(64));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.createTarget(request, "zhangsan", null));
        assertEquals("自动生成的目标 key 超过 128 个字符，请手工指定 targetKey", ex.getMessage());
    }

    @Test
    void targetRejectsUnknownBusinessLineUnsupportedEnvironmentAndUnusableNamespaceOrWorkloads() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        when(clusters.findById(9L)).thenReturn(null);
        McpK8sTargetSaveRequest request = targetRequest(null);

        request.setClusterId(9L);
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setClusterId(7L);

        request.setBusinessLineCodes(List.of("BL000999"));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setBusinessLineCodes(List.of());
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setBusinessLineCodes(List.of("BL000005"));

        // BL000008 只支持 SIT、PROD：和 BL000005 绑在一起时不能登记 test
        request.setBusinessLineCodes(List.of("BL000005", "BL000008"));
        request.setEnvironmentCode("test");
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setBusinessLineCodes(List.of("BL000005"));
        request.setEnvironmentCode("test");

        request.setNamespace("Test_OL");
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setNamespace("  ");
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setNamespace("test-ol");

        request.setWorkloads(List.of(" "));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        request.setWorkloads(List.of("OL Gateway"));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(request, "zhangsan", null));
        verify(targets, never()).insert(any());
    }

    @Test
    void updateTargetKeepsItsKeyAndReplacesBusinessLineBindings() {
        McpK8sClusterEntity cluster = cluster(7L, "测试 K8s", "https://rancher.example.com", true);
        when(clusters.findById(7L)).thenReturn(cluster);
        McpK8sTargetEntity existing = target(21L, "custom-key", 7L, "TEST", "test-ol", true);
        existing.setName("设备测试目标");
        when(targets.findById(21L)).thenReturn(existing);
        // 绑定表跟着 Mapper 调用变化，改前改后的快照才看得出来
        List<String> bound = new java.util.ArrayList<>(List.of("BL000008"));
        when(targets.findBusinessLineCodes(21L)).thenAnswer(invocation -> List.copyOf(bound));
        doAnswer(invocation -> {
            bound.clear();
            return 1;
        }).when(targets).deleteBusinessLineBindings(21L);
        when(targets.insertBusinessLineBinding(eq(21L), anyString())).thenAnswer(invocation -> {
            bound.add(invocation.getArgument(1));
            return 1;
        });
        when(targets.update(any())).thenReturn(1);
        McpK8sTargetSaveRequest request = targetRequest(null);
        request.setBusinessLineCodes(List.of("BL000005"));

        McpK8sTargetResponse response = service.updateTarget(21L, request, "zhangsan", "10.0.0.9");

        assertEquals("custom-key", response.targetKey());
        assertEquals("设备测试目标", response.name());
        assertEquals(List.of("BL000005"), response.businessLineCodes());
        verify(targets).deleteBusinessLineBindings(21L);
        verify(targets, never()).insertBusinessLineBinding(21L, "BL000008");
        ArgumentCaptor<String> before = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> after = ArgumentCaptor.forClass(String.class);
        verify(audit).operation(eq("zhangsan"), eq("ops:mcp-resource:update"), eq("UPDATE"), eq("MCP_K8S_TARGET"),
                eq("21"), before.capture(), after.capture(), eq("SUCCESS"), isNull(), eq("10.0.0.9"));
        assertTrue(before.getValue().contains("BL000008"));
        assertFalse(before.getValue().contains("BL000005"));
        assertFalse(after.getValue().contains("BL000008"));
        assertTrue(after.getValue().contains("BL000005"));
    }

    @Test
    void updateTargetRejectsAKeyTakenByAnotherTarget() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        when(targets.findById(21L)).thenReturn(target(21L, "custom-key", 7L, "TEST", "test-ol", true));
        when(targets.findBusinessLineCodes(21L)).thenReturn(List.of("BL000005"));
        when(targets.countByTargetKey("taken-key")).thenReturn(1);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateTarget(21L, targetRequest("taken-key"), "zhangsan", null));
        assertEquals("目标 key 已存在：taken-key", ex.getMessage());
        verify(targets, never()).update(any());
    }

    @Test
    void catalogListsOnlyEnabledTargetsOfEnabledClustersAndNeverTheToken() {
        McpK8sClusterEntity enabled = cluster(7L, "测试 K8s", "https://rancher.example.com", true);
        enabled.setTokenEncrypted("enc-must-not-leak");
        McpK8sClusterEntity disabled = cluster(8L, "停用集群", "https://old.example.com", false);
        when(targets.findAll(isNull(), isNull(), eq(true))).thenReturn(List.of(
                target(21L, "bl000005-test-k8s-test-ol", 7L, "TEST", "test-ol", true),
                target(22L, "bl000005-test-k8s-sit-ol", 8L, "SIT", "sit-ol", true)));
        when(clusters.findById(7L)).thenReturn(enabled);
        when(clusters.findById(8L)).thenReturn(disabled);
        when(targets.findBusinessLineCodes(21L)).thenReturn(List.of("BL000005"));

        List<Map<String, Object>> catalog = service.catalogTargets();

        assertEquals(1, catalog.size());
        Map<String, Object> item = catalog.getFirst();
        assertEquals("bl000005-test-k8s-test-ol", item.get("key"));
        assertEquals(7L, item.get("clusterId"));
        assertEquals(List.of("BL000005"), item.get("businessLineCodes"));
        assertEquals("TEST", item.get("environmentCode"));
        assertEquals("https://rancher.example.com", item.get("apiBaseUrl"));
        assertEquals(List.of("ol-gateway"), item.get("workloads"));
        assertEquals(List.of(Map.of("key", "diagnostic", "maxLines", 200, "timeoutSeconds", 10,
                "maxBytes", 65536, "maxEvents", 50)), item.get("profiles"));
        assertFalse(item.toString().contains("enc-must-not-leak"));
        assertNull(item.get("token"));
    }

    @Test
    void testTargetConnectionReportsMissingWorkloadsAsFailure() {
        when(clusters.findById(7L)).thenReturn(cluster(7L, "测试 K8s", "https://rancher.example.com", true));
        McpK8sTargetEntity target = target(21L, "bl000005-test-k8s-test-ol", 7L, "TEST", "test-ol", true);
        when(targets.findById(21L)).thenReturn(target);
        McpK8sTargetConnectionTestRequest request = new McpK8sTargetConnectionTestRequest();
        request.setTargetId(21L);

        when(diagnostics.missingWorkloads(any(), eq("test-ol"), eq(List.of("ol-gateway")))).thenReturn(List.of());
        assertTrue(service.testTargetConnection(request, "zhangsan", null).success());

        when(diagnostics.missingWorkloads(any(), eq("test-ol"), eq(List.of("ol-gateway")))).thenReturn(List.of("ol-gateway"));
        McpK8sConnectionTestResponse failed = service.testTargetConnection(request, "zhangsan", null);
        assertFalse(failed.success());
        assertEquals("命名空间可读，但找不到工作负载：ol-gateway", failed.message());
    }

    @Test
    void normalizeProfilesFillsDefaultsClampsToCeilingAndRejectsBadInput() {
        assertEquals(List.of(new McpK8sProfile("diagnostic", 200, 10, 65536, 50)), McpK8sService.normalizeProfiles(null));
        assertEquals(List.of(new McpK8sProfile("diagnostic", 200, 10, 65536, 50)), McpK8sService.normalizeProfiles(List.of()));
        assertEquals(List.of(new McpK8sProfile("wide", 1000, 5, 262144, 100)),
                McpK8sService.normalizeProfiles(List.of(new McpK8sProfile("wide", 5000, 5, 10 * 1024 * 1024, 500))));
        assertThrows(IllegalArgumentException.class,
                () -> McpK8sService.normalizeProfiles(List.of(new McpK8sProfile("a", 0, 1, 1, 1))));
        assertThrows(IllegalArgumentException.class,
                () -> McpK8sService.normalizeProfiles(List.of(new McpK8sProfile("a", 1, 1, 1, 1), new McpK8sProfile("a", 1, 1, 1, 1))));
        assertThrows(IllegalArgumentException.class,
                () -> McpK8sService.normalizeProfiles(List.of(new McpK8sProfile("bad key", 1, 1, 1, 1))));
    }

    // ================= helpers =================

    private McpK8sTargetSaveRequest targetRequest(String targetKey) {
        McpK8sTargetSaveRequest request = new McpK8sTargetSaveRequest();
        request.setTargetKey(targetKey);
        request.setClusterId(7L);
        request.setBusinessLineCodes(List.of("BL000005"));
        request.setEnvironmentCode("test");
        request.setNamespace("test-ol");
        request.setWorkloads(List.of("ol-gateway"));
        return request;
    }

    private static McpK8sClusterEntity cluster(Long id, String name, String apiBaseUrl, boolean enabled) {
        McpK8sClusterEntity entity = new McpK8sClusterEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setApiBaseUrl(apiBaseUrl);
        entity.setTokenEncrypted("enc-token");
        entity.setEnabled(enabled);
        return entity;
    }

    private static McpK8sTargetEntity target(Long id, String key, Long clusterId, String environment, String namespace,
                                             boolean enabled) {
        McpK8sTargetEntity entity = new McpK8sTargetEntity();
        entity.setId(id);
        entity.setTargetKey(key);
        entity.setClusterId(clusterId);
        entity.setName(key);
        entity.setEnvironmentCode(environment);
        entity.setNamespace(namespace);
        entity.setWorkloadsJson("[\"ol-gateway\"]");
        entity.setProfilesJson("[{\"key\":\"diagnostic\",\"maxLines\":200,\"timeoutSeconds\":10,\"maxBytes\":65536,\"maxEvents\":50}]");
        entity.setEnabled(enabled);
        return entity;
    }

    private static BusinessLineEntity line(String code, String name, String environments) {
        BusinessLineEntity entity = new BusinessLineEntity();
        entity.setBusinessLineCode(code);
        entity.setBusinessLineName(name);
        entity.setSupportedEnvironments(environments);
        entity.setEnabled(true);
        return entity;
    }

    private static McpProperties properties() {
        McpProperties properties = new McpProperties();
        properties.setMasterKey("test-mcp-master-key");
        return properties;
    }
}
