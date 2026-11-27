package com.agenthub.app.tenant;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;

/**
 * 请求级租户上下文。
 *
 * <h2>为什么必须是 {@link InheritableThreadLocal}</h2>
 * 工具是通过 {@code ToolInvoker} 在<b>另一个线程</b>上执行的
 * —— {@code Future.get(timeout)} 那套超时硬切要求调用跑在独立线程里。
 * 如果这里用普通 {@code ThreadLocal}，工具线程拿到的是 {@code null}，
 * 结果就是每个工具都得靠模型在参数里"自己报租户" —— 那是把租户隔离交给了模型，
 * 一条提示注入就能让它去查别人的知识库。
 *
 * <p>{@code Executors.newVirtualThreadPerTaskExecutor()} 的实现在
 * <b>提交任务的线程上</b>创建虚拟线程，因此 inheritable 的线程本地变量会自然继承下来。
 * 这条依赖容易被忽略，所以有一个专门的单测
 * （{@code TenantContextPropagationTest}）把它钉住：一旦 JDK 行为变了，测试会先红。
 *
 * <h2>失败要"关上"而不是"放行"</h2>
 * {@link #require()} 在取不到租户时直接抛错。安全上下文的缺失必须 fail-closed：
 * 让它退化成"不限租户"，就等于把多租户隔离变成一句注释。
 */
public final class TenantContext {

    private static final InheritableThreadLocal<String> CURRENT = new InheritableThreadLocal<>();

    private TenantContext() {
    }

    public static void set(String tenantId) {
        CURRENT.set(tenantId);
    }

    /** 当前租户，可能为 {@code null}。仅用于日志等可容忍缺失的场景。 */
    public static String current() {
        return CURRENT.get();
    }

    /**
     * 取当前租户，取不到即拒绝执行。
     *
     * @throws AgentException 租户上下文缺失
     */
    public static String require() {
        String tenantId = CURRENT.get();
        if (tenantId == null || tenantId.isBlank()) {
            throw AgentException.of(AgentErrorCode.AUTH_REQUIRED, "缺少租户上下文，拒绝执行");
        }
        return tenantId;
    }

    /**
     * 清理上下文。
     *
     * <p>必须在请求结束的 {@code finally} 里调用。容器线程会被复用，
     * 不清理就会出现"上一个租户的上下文被下一个请求继承"的串号 ——
     * 这类问题在低并发下几乎不可能被发现。
     */
    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 在指定租户身份下执行一段逻辑，结束后<b>恢复</b>原来的上下文。
     *
     * <h2>为什么是"恢复"而不是"清空"</h2>
     * 这个方法的主要使用者是 MCP 服务端 —— 它是一个<b>长驻进程</b>，
     * 在一个连接上先后处理多个租户的请求。如果 {@code finally} 里无脑 {@link #clear()}，
     * 就会出现两种失真：本层调用者原本的上下文被抹掉；
     * 而在嵌套调用（MCP 服务端内部又调了另一个需要租户的东西）时，
     * 外层上下文会被内层调用顺手清掉，表现为"外层的后续代码突然报未登录"。
     * 所以这里保存并在 finally 里还原，语义与事务的挂起/恢复一致。
     *
     * @param tenantId 要生效的租户
     * @param body     待执行逻辑，允许抛受检异常
     * @return body 的返回值
     */
    public static <T> T callWith(String tenantId, ThrowingSupplier<T> body) throws Exception {
        String previous = CURRENT.get();
        CURRENT.set(tenantId);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** 允许抛受检异常的逻辑块，供 {@link #callWith} 使用。 */
    @FunctionalInterface
    public interface ThrowingSupplier<T> {

        T get() throws Exception;
    }
}
