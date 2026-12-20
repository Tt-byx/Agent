package com.scenic.ai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.dto.Result;
import com.scenic.ai.security.JwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;

/**
 * Wave 0 · 安全底座。
 *
 * 设计要点：
 *   1. **无状态**：不建会话，身份完全来自 JWT —— 这是水平扩容的前提；
 *   2. **游客可用对话**：/api/chat 放行（导览服务的核心体验不该要求注册），由 Redis 限流兜底；
 *   3. **管理接口按角色收口**：后台/知识库/评测/分析类接口一律需要 ADMIN，
 *      修掉「管理接口全裸奔」这个最严重的问题；
 *   4. **401/403 返回 JSON**：前端拿到的仍是统一的 Result 结构，不会突然变成 HTML 错误页；
 *   5. CORS 复用 WebMvcConfigurer 里的全局配置（cors(withDefaults()) 会通过
 *      HandlerMappingIntrospector 拾取 MVC 的 CORS 规则），避免两处配置打架。
 */
@Configuration
@EnableWebSecurity
@Slf4j
public class SecurityConfig {

    private final ObjectMapper objectMapper;

    public SecurityConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtAuthFilter jwtAuthFilter) throws Exception {
        http
                // 纯 token API，无 Cookie 会话 → 关闭 CSRF（否则前端每个写请求都要带 csrf token）
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 公开：登录注册、健康检查（探活用）、MCP 端点、监控端点
                        // 注：/actuator/prometheus 生产环境应改为仅内网可访问
                        // 2026-10-29（D30）：/ws/** 已移除 —— WebSocket 链路整体删除，不再有该端点
                        .requestMatchers("/api/auth/**", "/api/system/health",
                                "/mcp", "/mcp/**", "/actuator/health", "/actuator/info",
                                "/actuator/prometheus").permitAll()
                        // 游客可用：对话入口（另有 Redis 限流与隔离键校验保护）
                        .requestMatchers("/api/chat", "/api/chat/**").permitAll()
                        // 2026-12-08 · 演示订单查询：按 visitorToken 隔离，只读
                        // 2026-12-09 · 扩到 /api/demo/**：新增支付发起/回调/取消，
                        // 全部靠「订单与支付单的 customerKey 归属校验」收口，不靠 URL 鉴权。
                        // 这些接口本身就是演示用，生产接真实支付时必须改成需要登录。
                        .requestMatchers("/api/demo/**").permitAll()
                        // 2026-12-10 · 景区场次（方案 §3.4 §3.5）：公开信息，游客未登录也要能看
                        .requestMatchers("/api/spot/**").permitAll()
                        // 2026-12-10 · 长期偏好读接口（方案 §4.4）：入口放行，
                        // 谁能读到什么由 IdentityResolver 解析出的 memoryKey 决定 ——
                        // 没有身份时返回空列表（而不是 401），游客也能看自己的偏好
                        .requestMatchers("/api/memory/**").permitAll()
                        // 2026-12-11 · 服务端时间（方案 §8.3 #5）：任何页面都要能校对时钟，
                        // 它本身不含任何身份信息，没有理由要求登录
                        .requestMatchers("/api/time").permitAll()
                        // 2026-12-11 · 拍照识景（方案 §6.3 S-04）：
                        // 识别不落库、不涉及归属，游客未登录也要能用（拍完才谈得上「登录保存」）
                        .requestMatchers("/api/vision/**").permitAll()
                        // 2026-12-11 · H5 历史会话侧边栏的两个只读接口。
                        // 为什么放行：游客打开侧边栏不该先吃一个 401（前端会把它误当「登录过期」），
                        // 而「游客没有历史」这件事由 Controller 用 {needLogin:true} 表达，语义更准。
                        // 只放行 GET 列表与 GET 单会话消息；重命名/删除/搜索仍然要求登录。
                        .requestMatchers(HttpMethod.GET, "/api/conversations",
                                "/api/conversations/*/messages").permitAll()
                        // 管理接口：必须管理员
                        .requestMatchers("/api/admin-ai/**", "/api/knowledge/**", "/api/rag/**",
                                "/api/analytics/**", "/api/dashboard/**",
                                "/api/visitor-profiles/**").hasRole("ADMIN")
                        // Wave 4 · 成本/延迟台账属于经营数据，仅管理员可见
                        .requestMatchers("/api/ops/**").hasRole("ADMIN")
                        // 其余（会话历史、反馈等）：登录即可，资源归属校验在业务层
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(this::writeUnauthorized)
                        .accessDeniedHandler(this::writeForbidden))
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

        log.info("[SECURITY] 安全过滤链就绪：无状态 JWT 认证；对话接口对游客开放；"
                + "管理接口需 ROLE_ADMIN");
        return http.build();
    }

    /** 密码哈希：BCrypt（自带盐、可调强度）—— 替换原先的明文存储 */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response,
                                   AuthenticationException exception) throws IOException {
        writeJson(response, 401, "未登录或登录已过期，请重新登录");
    }

    private void writeForbidden(HttpServletRequest request, HttpServletResponse response,
                                AccessDeniedException exception) throws IOException {
        log.warn("[SECURITY] 拒绝越权访问：{} {}（身份：{}）",
                request.getMethod(), request.getRequestURI(), request.getRemoteUser());
        writeJson(response, 403, "当前账号无权访问该资源");
    }

    private void writeJson(HttpServletResponse response, int code, String message) throws IOException {
        response.setStatus(code);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(Result.error(code, message)));
    }
}
