package com.tradehub.app.tx;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("InMemoryUnitOfWork：透传边界，不假装会回滚")
class InMemoryUnitOfWorkTest {

    @Nested
    @DisplayName("公开事实：这份装配不提供回滚")
    class Honesty {

        @Test
        @DisplayName("atomic() 恒为 false 且 describe() 说人话")
        void doesNotClaimAtomicity() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThat(unitOfWork.atomic()).isFalse();
            assertThat(unitOfWork.describe()).contains("透传").contains("回滚不会撤销");
        }

        @Test
        @DisplayName("依赖回滚的代码在这份装配下必须是错的 —— 所以回滚尝试要被计数")
        void rollbackAttemptsAreCounted() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThatThrownBy(() -> unitOfWork.inTransaction(() -> {
                throw new IllegalStateException("业务炸了");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(unitOfWork.stats().rollbackAttempts()).isEqualTo(1);
            assertThat(unitOfWork.stats().begun()).isEqualTo(1);
            assertThat(unitOfWork.stats().committed()).isZero();
        }
    }

    @Nested
    @DisplayName("控制流：顺序、返回值、异常类型")
    class ControlFlow {

        @Test
        @DisplayName("正常路径返回值原样带出，计数一致")
        void returnsValueAndCounts() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThat(unitOfWork.inTransaction(() -> "ok")).isEqualTo("ok");

            AtomicInteger sideEffect = new AtomicInteger();
            unitOfWork.runInTransaction(sideEffect::incrementAndGet);
            assertThat(sideEffect.get()).isEqualTo(1);

            assertThat(unitOfWork.stats()).isEqualTo(new InMemoryUnitOfWork.Stats(2, 2, 0));
        }

        @Test
        @DisplayName("事务里的异常原样抛出（包一层会让调用方的 catch 分支失效）")
        void exceptionTypeIsPreserved() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            RuntimeException original = new IllegalArgumentException("原样抛出");
            assertThatThrownBy(() -> unitOfWork.inTransaction(() -> {
                throw original;
            })).isSameAs(original);
        }

        @Test
        @DisplayName("Error 也照样原样抛出（不被当成业务失败吞掉）")
        void errorsPropagate() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThatThrownBy(() -> unitOfWork.inTransaction(() -> {
                throw new StackOverflowError("假装是 JVM 级故障");
            })).isInstanceOf(StackOverflowError.class);
            assertThat(unitOfWork.stats().rollbackAttempts()).isEqualTo(1);
        }

        @Test
        @DisplayName("空 work 被拒（否则会静默变成一次空事务，计数还照样 +1）")
        void nullWorkIsRejected() {
            assertThatThrownBy(() -> new InMemoryUnitOfWork().inTransaction(null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("work");
        }
    }
}
