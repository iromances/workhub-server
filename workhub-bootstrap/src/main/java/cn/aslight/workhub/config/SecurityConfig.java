package cn.aslight.workhub.config;

import cn.aslight.workhub.security.ImIntegrationTokenFilter;
import cn.aslight.workhub.security.A2aCredentialAuthenticationFilter;
import cn.aslight.workhub.security.JwtAuthenticationFilter;
import cn.aslight.workhub.security.McpAccessTokenAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableMethodSecurity
/**
 * SecurityConfig 模型。
 */
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   RestAuthenticationHandlers restAuthenticationHandlers,
                                                   JwtAuthenticationFilter jwtAuthenticationFilter,
                                                   McpAccessTokenAuthenticationFilter mcpAccessTokenAuthenticationFilter,
                                                   ImIntegrationTokenFilter imIntegrationTokenFilter,
                                                   A2aCredentialAuthenticationFilter a2aCredentialAuthenticationFilter) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint(restAuthenticationHandlers)
                        .accessDeniedHandler(restAuthenticationHandlers)
                )
                .authorizeHttpRequests(authorize -> authorize
                        // SSE 等异步请求的完成/错误派发再次进入过滤链时已无认证上下文（令牌过滤器只在首次请求解析）；
                        // 首次请求仍须通过下方规则，这里只放行已认证请求的后续派发。
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers(
                                "/api/system/ping",
                                "/api/auth/login",
                                "/api/auth/wecom/status",
                                "/api/auth/wecom/authorize",
                                "/api/auth/wecom/login",
                                "/api/auth/avatars/**",
                                "/api/wecom/callback/**",
                                "/.well-known/oauth-protected-resource",
                                "/.well-known/oauth-protected-resource/**",
                                "/.well-known/oauth-authorization-server",
                                "/oauth2/register",
                                "/oauth2/authorize",
                                "/oauth2/authorize/decision",
                                "/oauth2/token",
                                "/oauth2/revoke"
                        ).permitAll()
                        // 接入平台调 WorkHub 的系统间接口（REQ-f28567e3）：不走登录，放行后由下方注册的 ImIntegrationTokenFilter
                        // 按约定密钥把关；系统里没有配置密钥时该过滤器一律拒绝。
                        .requestMatchers("/api/agent/integration/**").permitAll()
                        .requestMatchers("/api/mcp/runtime").hasRole("MCP")
                        // REQ-79894896：A2A 对外入口用专用凭据，由入口的凭据过滤器鉴权（开关、来源、限流、401/403 都在过滤器里）；
                        // 卡片接口公开。这里放行后，未带有效凭据的请求走不到控制器。
                        .requestMatchers("/a2a/**").permitAll()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(mcpAccessTokenAuthenticationFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(imIntegrationTokenFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(a2aCredentialAuthenticationFilter, McpAccessTokenAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtAuthenticationFilterRegistration(
            JwtAuthenticationFilter filter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<McpAccessTokenAuthenticationFilter> mcpAccessTokenAuthenticationFilterRegistration(
            McpAccessTokenAuthenticationFilter filter) {
        FilterRegistrationBean<McpAccessTokenAuthenticationFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<ImIntegrationTokenFilter> imIntegrationTokenFilterRegistration(
            ImIntegrationTokenFilter filter) {
        FilterRegistrationBean<ImIntegrationTokenFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<A2aCredentialAuthenticationFilter> a2aCredentialAuthenticationFilterRegistration(
            A2aCredentialAuthenticationFilter filter) {
        // 只在安全链里跑一次，不作为容器过滤器重复执行。
        FilterRegistrationBean<A2aCredentialAuthenticationFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
