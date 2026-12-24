package cn.aslight.workhub.service.ops.lts;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AK/SK 签名。拼法用华为云官方文档的样例校验（规范请求的摘要与文档给出的值一致）；
 * 签名值是用 openssl 按文档公式独立算出来的期望值，不是拿本类自己算一遍。
 * 真正的确认要等拿到密钥后实测（T-01）：这里只能证明「按公式算对了」。
 */
class HuaweiRequestSignerTest {

    /** 官方样例的 SK 在文档里是打码的，这一组只用它的规范请求和摘要。文档：support.huaweicloud.com/devg-apisign/api-sign-algorithm-002.html */
    private static final String EMPTY_BODY_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String OFFICIAL_CANONICAL_HASH = "b25362e603ee30f4f25e7858e8a7160fd36e803bb2dfe206278659d71a9bcd7a";
    /** 仅用于测试的密钥，不是任何真实账号的。 */
    private static final String AK = "QTWATESTONLYKYUC";
    private static final String SK = "MFyfTESTONLY0123456789VmHc";

    @Test
    void canonicalRequestFollowsTheLayoutOfTheOfficialExample() {
        String canonical = HuaweiRequestSigner.canonicalRequest("GET",
                URI.create("https://service.region.example.com/v1/77b6a44cba5143ab91d13ab9a8ff44fd/vpcs/"),
                "limit=2&marker=13551d6b-755d-4757-b956-536f674975c0", "application/json", "20191115T033655Z", new byte[0]);

        assertEquals("GET\n/v1/77b6a44cba5143ab91d13ab9a8ff44fd/vpcs/\nlimit=2&marker=13551d6b-755d-4757-b956-536f674975c0\n"
                + "content-type:application/json\nhost:service.region.example.com\nx-sdk-date:20191115T033655Z\n\n"
                + "content-type;host;x-sdk-date\n" + EMPTY_BODY_HASH, canonical);
        // 与官方文档给出的摘要逐位一致：头部后空一行、结尾不带换行，这两处最容易拼错。
        assertEquals(OFFICIAL_CANONICAL_HASH, HuaweiRequestSigner.sha256(canonical));
        assertEquals("SDK-HMAC-SHA256\n20191115T033655Z\n" + OFFICIAL_CANONICAL_HASH,
                HuaweiRequestSigner.stringToSign("20191115T033655Z", canonical));
        // openssl dgst -sha256 -hmac 独立算出的值。
        assertEquals("e76c0c82af097bcd38e646578e2576d53972b82e73cdc07a9adee6d0ef79c5db",
                HuaweiRequestSigner.signature(SK, HuaweiRequestSigner.stringToSign("20191115T033655Z", canonical)));
    }

    @Test
    void signsTheLtsContentQueryAndNeverEchoesTheSecretKey() {
        String body = "{\"start_time\":\"1795000000000\",\"end_time\":\"1795000060000\",\"labels\":{\"appName\":\"scf-payment\",\"level\":\"ERROR\"},"
                + "\"is_desc\":true,\"search_type\":\"init\",\"limit\":500,\"is_count\":false,\"highlight\":false}";
        URI uri = URI.create("https://lts.cn-north-4.myhuaweicloud.com/v2/071fe2459cf64d75822dtest00000001"
                + "/groups/071fe245-9cf6-4d75-822d-000000000001/streams/071fe245-9cf6-4d75-822d-000000000002/content/query");

        HuaweiRequestSigner.Signed signed = HuaweiRequestSigner.sign("post", uri, "application/json;charset=utf8",
                body.getBytes(StandardCharsets.UTF_8), AK, SK, Instant.parse("2026-12-25T09:30:00Z"));

        assertEquals("20261225T093000Z", signed.date());
        assertEquals("5f90bc30258f0650f4679bb28559039dedbe4694eeacc873a42c827775e306ce",
                HuaweiRequestSigner.sha256(body));
        assertEquals("SDK-HMAC-SHA256 Access=" + AK + ", SignedHeaders=content-type;host;x-sdk-date, "
                + "Signature=c8a8af687a1fbfbf50b69a9fcaf884373ef0b44aa5f94bb698b9c38f3db00f0e", signed.authorization());
        // 换一个密钥，签名就不同；AK 在结果里，SK 不在。
        String other = HuaweiRequestSigner.sign("POST", uri, "application/json;charset=utf8",
                body.getBytes(StandardCharsets.UTF_8), AK, SK + "x", Instant.parse("2026-12-25T09:30:00Z")).authorization();
        assertTrue(!other.equals(signed.authorization()));
        assertFalse(signed.authorization().contains(SK));
    }

    @Test
    void methodAndHeaderValuesAreNormalisedAndEmptyBodyMeansEmptyPayload() {
        URI uri = URI.create("https://lts.cn-north-4.myhuaweicloud.com/v2/p/groups/g/streams/s/content/query");
        String canonical = HuaweiRequestSigner.canonicalRequest("post", uri, "", "Application/JSON; Charset=UTF8 ", "20261225T093000Z", null);
        assertTrue(canonical.startsWith("POST\n/v2/p/groups/g/streams/s/content/query\n\n"));
        assertTrue(canonical.contains("\ncontent-type:application/json; charset=utf8\nhost:lts.cn-north-4.myhuaweicloud.com\nx-sdk-date:20261225T093000Z\n\n"));
        assertTrue(canonical.endsWith("\n" + EMPTY_BODY_HASH));
    }

    @Test
    void pathSegmentsArePercentEncodedAndSecretKeyNeverAppearsInFailures() {
        assertEquals("/", HuaweiRequestSigner.canonicalPath(""));
        assertEquals("/", HuaweiRequestSigner.canonicalPath(null));
        assertEquals("/v2/p%201/groups/g/%E4%B8%AD/s~1/content/query",
                HuaweiRequestSigner.canonicalPath("/v2/p 1/groups/g/中/s~1/content/query"));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> HuaweiRequestSigner.signature(SK, null));
        assertEquals("无法计算请求签名", error.getMessage());
        assertFalse(String.valueOf(error.getCause()).contains(SK));
    }
}
