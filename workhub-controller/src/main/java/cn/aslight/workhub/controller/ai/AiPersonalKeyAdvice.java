package cn.aslight.workhub.controller.ai;

import cn.aslight.workhub.common.api.ApiResponse;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

/**
 * 个人 AI 密钥接口的请求体里带着明文密钥，所以把请求结构收紧（与记忆写入的请求相同）：体积有上限，不带未知字段，
 * 不接受重复键与尾随内容；校验失败时只回一句固定文案，不把请求内容或校验异常交给全局处理器写进日志
 * （校验异常的文本里带着被拒绝的字段值）。
 */
@RestControllerAdvice(assignableTypes = AiPersonalKeyController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AiPersonalKeyAdvice extends RequestBodyAdviceAdapter {
    private static final int MAX_BODY = 8 * 1024;
    private static final String INVALID = "AIServer Key 格式不正确，须为 1 到 512 个字符且不含空白";

    private final ObjectMapper json;

    public AiPersonalKeyAdvice(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type type,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        byte[] raw = input.getBody().readNBytes(MAX_BODY + 1);
        try {
            if (raw.length > MAX_BODY) throw new IllegalArgumentException();
            json.readerFor(parameter.getParameterType()).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).readValue(raw);
        } catch (RuntimeException ex) {
            throw new HttpMessageNotReadableException("请求包含未知字段或格式错误", input);
        }
        return new HttpInputMessage() {
            @Override public org.springframework.http.HttpHeaders getHeaders() { return input.getHeaders(); }
            @Override public InputStream getBody() { return new ByteArrayInputStream(raw); }
        };
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ApiResponse<Void>> invalid() {
        return ResponseEntity.badRequest().body(ApiResponse.failure(INVALID));
    }
}
