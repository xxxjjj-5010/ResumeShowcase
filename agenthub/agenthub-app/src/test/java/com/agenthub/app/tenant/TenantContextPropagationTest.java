package com.agenthub.app.tenant;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户上下文能否穿过 {@code ToolInvoker} 的线程边界。
 *
 * <h2>这个测试在防什么</h2>
 * 工具不是在调用方线程上执行的 —— {@code ToolInvoker} 为了能硬切超时，
 * 把每次调用提交到一个虚拟线程上跑。所以租户上下文能否被工具看到，
 * 取决于 {@link InheritableThreadLocal} 对虚拟线程是否生效。
 *
 * <p>这是<b>对 JDK 行为的依赖</b>，不是对业务逻辑的依赖。这类依赖最危险的地方在于：
 * 一旦不成立，后果不是报错而是"静默地拿不到租户" —— 如果代码写成了
 * "取不到就当作不限租户"，那多租户隔离就在某次 JDK 升级后悄悄失效了，
 * 而且测试全绿。所以这里有两个测试：一个证明继承成立，一个证明取不到时<b>拒绝执行</b>。
 */
@DisplayName("租户上下文跨线程传播")
class TenantContextPropagationTest {

    private static final String CAPABILITY = "probe.read";

    private static ToolRegistry registryCollectingInto(List<String> seen) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ToolDescriptor.local("probe", CAPABILITY, "测试用能力", "{}"),
                args -> {
                    // 注意：这里读的是工具执行线程上的上下文，与调用方线程无关
                    seen.add(TenantContext.current());
                    return "ok";
                });
        return registry;
    }

    @Test
    @DisplayName("在虚拟线程上设置的租户，工具执行线程里读得到")
    void tenantIsVisibleInsideToolThread() throws InterruptedException {
        List<String> seen = new ArrayList<>();
        ToolInvoker invoker = new ToolInvoker(registryCollectingInto(seen));

        Thread.ofVirtual().start(() -> {
            TenantContext.set("tenant-a");
            try {
                invoker.invoke(CAPABILITY, "{}");
            } finally {
                TenantContext.clear();
            }
        }).join();

        assertThat(seen).as("工具跑在另一个线程上，但必须能看到租户").containsExactly("tenant-a");
    }

    @Test
    @DisplayName("没有租户上下文时工具拒绝执行，而不是当作不限租户放行")
    void missingTenantFailsClosed() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ToolDescriptor.local("probe", CAPABILITY, "测试用能力", "{}"),
                args -> TenantContext.require());

        // 没有设置上下文就调用。
        // 断言的是<b>原始错误码</b>而不是"抛了异常就算过"：租户缺失是调用方责任（A 段），
        // 它必须原样透出，不能被 ToolInvoker 包成 B0101（工具全部降级）——
        // 前者接口层返回 401，后者返回 5xx，而且会把一次"忘了传租户"记成"知识库挂了"。
        assertThatThrownBy(() -> new ToolInvoker(registry).invoke(CAPABILITY, "{}"))
                .isInstanceOf(AgentException.class)
                .satisfies(e -> {
                    AgentException ae = (AgentException) e;
                    assertThat(ae.getCode()).isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode());
                    assertThat(ae.isCallerFault()).isTrue();
                });
    }

    @Test
    @DisplayName("清理之后不再泄漏到下一个请求")
    void clearRemovesContext() {
        TenantContext.set("tenant-a");
        assertThat(TenantContext.current()).isEqualTo("tenant-a");

        TenantContext.clear();

        assertThat(TenantContext.current()).isNull();
        assertThatThrownBy(TenantContext::require).isInstanceOf(AgentException.class);
    }
}
