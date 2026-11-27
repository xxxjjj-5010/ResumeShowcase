package com.agenthub.app.web;

import com.agenthub.app.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 从请求头解析租户并注入 {@link TenantContext}（<b>仅作用于文档端点</b>）。
 *
 * <h2>为什么它只覆盖 {@code /api/documents/**}</h2>
 * 其余端点（对话、知识库、缓存）都把 {@code tenantId} 放在请求体里，并且已经在各自
 * 的控制器里设置过上下文。给它们再加一层"请求头也能决定租户"的入口，
 * 等于把"租户从哪来"变成两个答案 —— 而两个答案的系统里，
 * 攻击者只需要找到被实现得更宽松的那一个。
 *
 * <p>所以这里用 {@link #shouldNotFilter} 把作用域钉死：这是<b>新增端点的接入适配</b>，
 * 不是对既有身份的改道。
 *
 * <h2>它与简历里"解析 JWT 后注入"的关系</h2>
 * 真实的 JWT 解析属于网关/鉴权层，本工程没有实现那一层（也刻意没有引入一套
 * 半成品鉴权）。这里做的是<b>同一件事的下游部分</b>：把"已认证的身份"
 * 落到 {@code TenantContext} 上，并且<b>永不清空后不恢复</b> ——
 * {@code finally} 一定调用 {@link TenantContext#clear()}，因为容器线程会被复用，
 * 不清理就会出现"上一个租户的上下文被下一个请求继承"的串号。
 *
 * <p>⚠️ 这个头<b>不做任何校验</b>：任何人带 {@code X-Tenant-Id: t-other} 都能冒充。
 * 它的定位是"本地联调/演示时的身份注入点"，生产部署必须由网关或鉴权过滤器
 * 在它之前把不可信的头剥掉。这条限制写在这里，是因为"看起来能用的鉴权"
 * 比"明确没有鉴权"更危险。
 */
@Component
public class TenantHeaderFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(TenantHeaderFilter.class);

    /** 与聊天端点一致的租户头命名，避免出现两套约定。 */
    private static final String TENANT_HEADER = "X-Tenant-Id";

    private static final String SCOPE = "/api/documents";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith(SCOPE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String tenantId = request.getHeader(TENANT_HEADER);
        if (tenantId == null || tenantId.isBlank()) {
            // 不设置 → 端点里的 TenantContext.require() 会 fail-closed 地拒绝。
            // 这是正确的默认：没有身份就不该能上传或签发下载地址。
            log.debug("文档请求未携带 {}，将由端点按未认证处理 path={}", TENANT_HEADER, request.getRequestURI());
            chain.doFilter(request, response);
            return;
        }
        TenantContext.set(tenantId.trim());
        try {
            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }
}
