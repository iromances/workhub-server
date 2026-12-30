package cn.aslight.workhub.service.collaboration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * REQ-79894896：出站连接访问对端时使用的 Bearer 令牌，来自配置 {@code workhub.collaboration.a2a.credentials.<引用名>}。
 * 令牌只存在于配置，连接表只保存引用名。启动时绑定一次，之后不变。
 * 引用名没有配置或配置为空白时解析为空，对应连接因此不可用，绝不回落为空令牌。
 */
@Component
public class A2aPeerCredentials {
    public static final String PREFIX = "workhub.collaboration.a2a.credentials";

    private final Map<String, String> tokens;

    @Autowired
    public A2aPeerCredentials(Environment environment) {
        this(Binder.get(environment).bind(PREFIX, Bindable.mapOf(String.class, String.class)).orElse(Map.of()));
    }

    private A2aPeerCredentials(Map<String, String> configured) {
        var usable = new LinkedHashMap<String, String>();
        // YAML 里只写引用名不写值时绑定到空值，按未配置处理。
        configured.forEach((reference, token) -> {
            if (reference != null && !reference.isBlank() && token != null && !token.isBlank()) usable.put(reference, token);
        });
        tokens = Map.copyOf(usable);
    }

    /** 测试与未装配时使用：没有配置任何令牌。 */
    public static A2aPeerCredentials none() { return new A2aPeerCredentials(Map.of()); }

    /** 引用名对应的令牌；没有配置或配置为空白时为空。 */
    public Optional<String> token(String reference) {
        if (reference == null || reference.isBlank()) return Optional.empty();
        String token = tokens.get(reference);
        return token == null ? Optional.empty() : Optional.of(token);
    }

    public boolean configured(String reference) { return token(reference).isPresent(); }
}
