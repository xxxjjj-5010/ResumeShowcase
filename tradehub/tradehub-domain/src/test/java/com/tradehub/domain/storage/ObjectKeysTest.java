package com.tradehub.domain.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对象键的构造与校验测试。
 *
 * <h2>这个类要证的两件事（双向断言）</h2>
 * <ol>
 *   <li><b>合法的键都放行</b>：三类业务键（发票 / 凭证 / 对账）都能被构造出来，
 *       且形状就是文档里承诺的那样 —— 否则"键是唯一入口"就是一句空话；</li>
 *   <li><b>每一类越界都被拒</b>：路径穿越（{@code .} / {@code ..}）、前导尾随斜杠、
 *       连续斜杠、反斜杠、非法字符、超长、空段 —— 逐条构造并断言抛错。
 *       否则"路径穿越防护"只是注释里的宣称。</li>
 * </ol>
 *
 * <p>这个类<b>不碰存储</b>，所以每条断言都是纯字符串比对，跑起来是毫秒级。
 * 这正是把键规则放进领域层（而不是塞进 {@code MinioObjectStorage} 内部）的收益：
 * 校验能被穷举测，而真实现那边只剩"把合法的键发出去"。
 */
class ObjectKeysTest {

    @Nested
    @DisplayName("键构造：三类业务键的形状")
    class Construct {

        @Test
        @DisplayName("发票：一个订单一个键（重开票覆盖同一份，而不是堆出 -2 / -3）")
        void invoiceKeyIsPerOrder() {
            assertThat(ObjectKeys.invoice("2026092915080880300000"))
                    .isEqualTo("invoice/2026092915080880300000.json");
            // 同一个订单两次构造必须得到同一个键 —— 这正是"重开票 = 覆盖"的前提。
            assertThat(ObjectKeys.invoice("ORD-1")).isEqualTo(ObjectKeys.invoice("ORD-1"));
        }

        @Test
        @DisplayName("售后凭证：订单号 + 凭证号两段，凭证号由服务端生成")
        void evidenceKeyHasTwoSegments() {
            assertThat(ObjectKeys.afterSalesEvidence("ORD-1", "ev-20260929T152000-1"))
                    .isEqualTo("after-sales/ORD-1/ev-20260929T152000-1");
        }

        @Test
        @DisplayName("对账文件：按日期分层（一天几十轮、一年上万份，平铺会让「打包这个月」退化成全表扫描）")
        void reconciliationKeyIsDated() {
            assertThat(ObjectKeys.reconciliationReport("20260929", "r152000-1"))
                    .isEqualTo("reconciliation/20260929/r152000-1.json");
        }

        @Test
        @DisplayName("前缀是业务契约：排障时要能靠它直接在桶里按前缀找东西")
        void prefixesAreStable() {
            assertThat(ObjectKeys.PREFIX_INVOICE).isEqualTo("invoice");
            assertThat(ObjectKeys.PREFIX_AFTER_SALES).isEqualTo("after-sales");
            assertThat(ObjectKeys.PREFIX_RECONCILIATION).isEqualTo("reconciliation");
        }
    }

    @Nested
    @DisplayName("校验：合法键原样放行")
    class Accept {

        @Test
        void acceptsPlainNestedKey() {
            assertThat(ObjectKeys.validate("invoice/ORD-1.json")).isEqualTo("invoice/ORD-1.json");
        }

        @Test
        @DisplayName("点号与连字符是允许字符（它们出现在订单号与扩展名里）")
        void acceptsDotsAndDashes() {
            assertThat(ObjectKeys.validate("a.b-c_d/e.f")).isEqualTo("a.b-c_d/e.f");
        }

        @Test
        @DisplayName("'a..b' 是合法文件名，不应被当成路径穿越（只有整段等于 .. 才危险）")
        void acceptsDoubleDotInsideSegment() {
            assertThat(ObjectKeys.validate("invoice/report..final.json"))
                    .isEqualTo("invoice/report..final.json");
        }
    }

    @Nested
    @DisplayName("路径穿越防护：逐类越界都必须被拒")
    class RejectTraversal {

        @Test
        @DisplayName("整段 '..' 是唯一真正的穿越入口")
        void rejectsParentSegment() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/../secret.json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("..");
            assertThatThrownBy(() -> ObjectKeys.validate(".."))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("整段 '.' 同样拒绝（它会让键在归一化后变成另一个键）")
        void rejectsCurrentSegment() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/./x.json"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("反斜杠一律拒绝：Windows 客户端会把它当分隔符，同一个键在两边是两个路径")
        void rejectsBackslash() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice\\ORD-1.json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("backslash");
        }

        @Test
        @DisplayName("前导 / 尾随 / 连续斜杠都拒绝（它们会产生空段）")
        void rejectsEmptySegments() {
            assertThatThrownBy(() -> ObjectKeys.validate("/invoice/x.json"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/x.json/"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ObjectKeys.validate("invoice//x.json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("empty segment");
        }
    }

    @Nested
    @DisplayName("字符白名单：只允许 A-Z a-z 0-9 . _ -")
    class RejectCharacters {

        @Test
        @DisplayName("非 ASCII 一律拒绝（未编码的非 ASCII 进 URL 后一半客户端 403）")
        void rejectsNonAscii() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/订单12.json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("disallowed character");
        }

        @Test
        void rejectsSpace() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/my file.json"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("百分号也拒绝：双重编码（%2e%2e%2f）是绕过字符串检查的常见手法")
        void rejectsPercentSign() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/%2e%2e%2fsecret"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void rejectsBlankAndNull() {
            assertThatThrownBy(() -> ObjectKeys.validate(null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ObjectKeys.validate("   "))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("长度与段构造")
    class LengthAndSegments {

        @Test
        void rejectsOverlongKey() {
            String tooLong = "a/".repeat(300) + "b";
            assertThatThrownBy(() -> ObjectKeys.validate(tooLong))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("too long");
        }

        @Test
        @DisplayName("单段超长也拒绝：一个 200 字符的段名在排障时读不动、也多半是拼错了")
        void rejectsOverlongSegment() {
            assertThatThrownBy(() -> ObjectKeys.validate("invoice/" + "x".repeat(200) + ".json"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("构造用的段不允许自带斜杠（否则调用点就能绕过前缀约定）")
        void rejectsSlashInsideConstructorArg() {
            assertThatThrownBy(() -> ObjectKeys.invoice("ORD/1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("single path segment");
        }

        @Test
        @DisplayName("构造用的段不允许首尾空格 —— 静默 trim 会让「写进去」与「按原样查」变成两个键")
        void rejectsWhitespaceInsideConstructorArg() {
            assertThatThrownBy(() -> ObjectKeys.invoice(" ORD-1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("whitespace");
        }

        @Test
        void rejectsBlankConstructorArg() {
            assertThatThrownBy(() -> ObjectKeys.invoice("  "))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ObjectKeys.afterSalesEvidence("ORD-1", ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ObjectKeys.reconciliationReport("20260929", null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
