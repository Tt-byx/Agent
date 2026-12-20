package com.scenic.ai.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.dto.Result;
import com.scenic.ai.gateway.resilience.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import com.scenic.ai.entity.User;
import com.scenic.ai.mapper.UserMapper;
import com.scenic.ai.security.AuthUser;
import com.scenic.ai.security.CurrentUser;
import com.scenic.ai.security.IdentityResolver;
import com.scenic.ai.security.JwtService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Wave 0 · 身份认证。
 *
 * 相对旧实现的三处升级（对应路线图 B10 / B5）：
 *   1. **token 从「UUID 存内存 Map」换成 JWT** —— 无状态、可水平扩容、携带角色、有明确过期时间；
 *      旧方案重启即全员掉线，且多实例部署必然不一致。
 *   2. **密码从明文换成 BCrypt** —— 并对历史明文账号做**渐进式升级**：登录成功时自动改写为哈希，
 *      不打断存量账号。
 *   3. **新增游客凭证签发** —— visitorId 改由服务端生成并签名，客户端无法再伪造他人身份
 *      读取其跨会话记忆（原实现里 visitorId 完全由前端声明）。
 */
@RestController
@RequestMapping("/api/auth")
@Slf4j
public class AuthController {

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    /**
     * 2026-12-10 · 游客态生成的待确认单迁移（方案 §2.5）。
     *
     * <p>用 {@link IdentityResolver#parseVisitorId} 而不是 {@code memoryKey(null)}：
     * 登录接口执行时**还没有登录态**（Spring Security 上下文里没有 principal），
     * 只能从请求体里的 visitorToken 解析出游客 id。这也是唯一一处「客户端传了凭证、
     * 但数据库里还没登录用户」的场景，所以必须显式走游客凭证校验而不是身份解析。
     */
    @Autowired
    private IdentityResolver identityResolver;

    @Autowired
    private DemoPreviewService previewService;

    @Autowired
    private RateLimiter rateLimiter;

    @Value("${demo.seed.enabled:false}")
    private boolean seedEnabled;

    @Value("${demo.gateway.mode:mock}")
    private String gatewayMode;

    /**
     * 2026-10-29（D06）· 占位哈希，用于「用户不存在」时做一次等价耗时的 BCrypt 比对。
     *
     * <p>必须是**合法**的 bcrypt 串：如果给个随便的字符串，{@code matches()} 会立刻返回 false，
     * 时间差又回来了，这个修复就白做了。启动时生成一次即可（约 100ms，单例只算一次）。
     */
    private final String dummyPasswordHash = new BCryptPasswordEncoder().encode("scenic-timing-dummy");

    // 负数与自增账号分区。身份完全由服务端生成，不写入用户表。
    @PostMapping("/trial")
    public Result<Map<String, Object>> trial(@RequestBody Map<String, String> body, HttpServletRequest request) {
        if (!"mock".equalsIgnoreCase(gatewayMode)) {
            return Result.error(403, "当前环境未开放临时体验");
        }
        if (!rateLimiter.allow("trial:" + request.getRemoteAddr(), "ip")) {
            return Result.error(429, "体验请求较多，请稍后再试");
        }
        User user = trialUser(UUID.randomUUID().getLeastSignificantBits() | Long.MIN_VALUE);
        Map<String, Object> data = new HashMap<>();
        data.put("token", jwtService.issueTrialToken(user.getId()));
        data.put("user", toUserInfo(user));
        data.put("migratedPreviews", migrateGuestPreviews(body.get("visitorToken"), user));
        return Result.success(data);
    }

    private User trialUser(long id) {
        User user = new User();
        user.setId(id);
        user.setUsername("trial");
        user.setNickname("体验访客");
        user.setRole("visitor");
        return user;
    }

    @PostMapping("/register")
    public Result<Map<String, Object>> register(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");
        String nickname = body.get("nickname");

        if (username == null || username.isBlank()) {
            return Result.error(400, "用户名不能为空");
        }
        if (username.length() > 32) {
            return Result.error(400, "用户名最长 32 个字符");
        }
        if (password == null || password.length() < 6) {
            return Result.error(400, "密码至少 6 位");
        }
        if (password.length() > 64) {
            return Result.error(400, "密码最长 64 位");
        }
        // 2026-10-29（D07）：BCrypt 的硬限制是 **72 字节**，不是 72 个字符。
        // 中文一个字 3 字节 → 64 个汉字 = 192 字节 → passwordEncoder.encode() 抛
        // IllegalArgumentException → 落到全局兜底变成 500「服务内部错误」。
        // 校验必须在 encode 之前，而且必须按字节算。
        int passwordBytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (passwordBytes > 72) {
            return Result.error(400,
                    "密码过长：最多 72 字节（约 24 个中文字符，或 72 个英文字符）");
        }

        Long exists = userMapper.selectCount(
                new LambdaQueryWrapper<User>().eq(User::getUsername, username));
        if (exists > 0) {
            return Result.error(400, "用户名已存在");
        }

        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(password));
        user.setNickname(nickname != null ? nickname : username);
        user.setRole("visitor");
        user.setStatus(1);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userMapper.insert(user);

        // 新用户也可能是「先游客下单、再注册」的路径，同样要把他名下待确认的单子认领过来
        int migratedPreviews = migrateGuestPreviews(body.get("visitorToken"), user);
        return Result.success(tokenPayload(user, migratedPreviews));
    }

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");

        if (username == null || password == null) {
            return Result.error(400, "用户名和密码不能为空");
        }

        // 注意：不能再把密码写进查询条件（旧实现 .eq(User::getPassword, password) 是明文比对）
        User user = userMapper.selectOne(
                new LambdaQueryWrapper<User>().eq(User::getUsername, username));

        // 2026-10-29（D06）· 账号枚举的时序侧信道。
        // 原实现是 `user == null || !passwordMatches(...)`，|| 短路：用户不存在时**根本不跑 BCrypt**。
        // 而 BCrypt 约 100ms、数据库查询约 5ms —— 响应时间差 20 倍，多次采样取中位数
        // 就能判定账号是否存在。文案层早就统一成「用户名或密码错误」，时序层没跟上，属于「看起来防了」。
        // 这里让用户不存在时也做一次等价耗时的比对，把两条分支的时间对齐。
        if (user == null) {
            passwordEncoder.matches(password, dummyPasswordHash);
        }
        if (user == null || !passwordMatchesAndMaybeUpgrade(password, user)
                || (!seedEnabled && "demo".equalsIgnoreCase(user.getUsername()) && "demo123456".equals(password))) {
            // 不区分「用户不存在」与「密码错误」，避免账号枚举
            return Result.error(401, "用户名或密码错误");
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            return Result.error(403, "账号已被禁用");
        }

        // 2026-12-10 · 登录成功、签发 token 之前，把游客态名下的待确认单迁移到 user:{id}（方案 §2.5）。
        // 不迁移的话，游客点「确认预订」→ 弹登录 → 登录成功后那张预览单会因为归属键变了
        // 而被 DemoPreviewService.require 判定「无权操作」，演示脚本第 2 步就断在这里。
        // 返回条数给前端：登录后可以直接续上刚才那个「确认」动作，不用游客再点一次。
        int migratedPreviews = migrateGuestPreviews(body.get("visitorToken"), user);
        return Result.success(tokenPayload(user, migratedPreviews));
    }

    /**
     * 把游客名下的待确认单迁移到登录用户名下（方案 §2.5）。
     *
     * <p>只迁 {@code PREVIEW} 且未过期的：已下单的归属已由订单自己记录，
     * 过期的迁过去也用不了。返回迁移条数，0 表示「本来就没有待确认单」——
     * 这是常态，不该当成异常。
     */
    private int migrateGuestPreviews(String visitorToken, User user) {
        if (visitorToken == null || visitorToken.isBlank() || user.getId() == null) {
            return 0;
        }
        String guestKey = identityResolver.parseVisitorId(visitorToken);
        if (guestKey == null || guestKey.isBlank()) {
            // 凭证过期/被篡改：静默跳过。登录本身不该因为一个可选字段失败
            log.info("[AUTH] 登录携带的 visitorToken 无效，跳过待确认单迁移");
            return 0;
        }
        int migrated = previewService.migrateOwner(guestKey, "user:" + user.getId());
        if (migrated > 0) {
            log.info("[AUTH] 用户 {} 登录，已从 {} 迁移 {} 张待确认单", user.getId(), guestKey, migrated);
        }
        return migrated;
    }

    /** 当前登录用户信息（身份由 JWT 过滤链注入，不再手工解析请求头） */
    @GetMapping("/me")
    public Result<Map<String, Object>> me() {
        AuthUser current = CurrentUser.get();
        if (current == null) {
            return Result.error(401, "未登录");
        }
        User user = current.id() < 0 ? trialUser(current.id()) : userMapper.selectById(current.id());
        if (user == null) {
            return Result.error(404, "用户不存在");
        }
        return Result.success(toUserInfo(user));
    }

    /**
     * 签发游客凭证。
     *
     * **visitorId 由服务端生成**，不接受客户端声明 —— 这是防越权的关键：
     * 若允许客户端自带 id，攻击者声明别人的 id 即可读到其跨会话长期记忆。
     * 前端把返回的 visitorToken 存本地，之后随对话请求携带。
     */
    @PostMapping("/guest")
    public Result<Map<String, Object>> guest() {
        String visitorId = "guest-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String visitorToken = jwtService.issueGuestToken(visitorId);

        Map<String, Object> data = new HashMap<>();
        data.put("visitorId", visitorId);
        data.put("visitorToken", visitorToken);
        log.info("[AUTH] 已签发游客凭证：{}", visitorId);
        return Result.success(data);
    }

    /**
     * 校验密码，并对历史明文密码做渐进式升级。
     * 迁移期结束后（存量账号全部登录过一次）可删除明文分支。
     */
    private boolean passwordMatchesAndMaybeUpgrade(String rawPassword, User user) {
        String stored = user.getPassword();
        if (stored == null || stored.isBlank()) {
            return false;
        }

        if (isBcryptHash(stored)) {
            return passwordEncoder.matches(rawPassword, stored);
        }

        // 历史明文密码：比对成功后立刻改写为 BCrypt
        if (stored.equals(rawPassword)) {
            user.setPassword(passwordEncoder.encode(rawPassword));
            user.setUpdatedAt(LocalDateTime.now());
            userMapper.updateById(user);
            log.info("[SECURITY] 检测到明文历史密码，已自动升级为 BCrypt：userId={}", user.getId());
            return true;
        }
        return false;
    }

    private boolean isBcryptHash(String value) {
        return value.startsWith("$2a$") || value.startsWith("$2b$") || value.startsWith("$2y$");
    }

    private Map<String, Object> tokenPayload(User user, int migratedPreviews) {
        Map<String, Object> data = new HashMap<>();
        data.put("token", jwtService.issueUserToken(user.getId(), user.getUsername(), user.getRole()));
        data.put("user", toUserInfo(user));
        // 前端据此判断「登录后要不要自动续上刚才那个确认动作」
        data.put("migratedPreviews", migratedPreviews);
        return data;
    }

    private Map<String, Object> toUserInfo(User user) {
        Map<String, Object> info = new HashMap<>();
        info.put("id", user.getId() < 0 ? user.getId().toString() : user.getId());
        info.put("username", user.getUsername());
        info.put("nickname", user.getNickname());
        info.put("role", user.getRole());
        return info;
    }
}
