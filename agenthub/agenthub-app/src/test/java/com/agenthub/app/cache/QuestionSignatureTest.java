package com.agenthub.app.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("提问指纹：归一化 / 硬否决 / 存储键")
class QuestionSignatureTest {

    @Nested
    @DisplayName("归一化")
    class Normalization {

        @Test
        @DisplayName("标点、空白、大小写、全角数字都不影响指纹")
        void formDifferencesAreErased() {
            QuestionSignature a = QuestionSignature.of("出差住宿费标准是多少？");
            QuestionSignature b = QuestionSignature.of("  出差住宿费标准是多少  ");
            QuestionSignature c = QuestionSignature.of("出差住宿费标准是多少");

            assertThat(a.normalized()).isEqualTo("出差住宿费标准是多少");
            assertThat(b.normalized()).isEqualTo(a.normalized());
            assertThat(c.normalized()).isEqualTo(a.normalized());
            assertThat(a.storageKey()).isEqualTo(b.storageKey()).isEqualTo(c.storageKey());
        }

        @Test
        @DisplayName("全角数字转半角 —— 中文输入法下这是最常见的「看起来一样」")
        void fullWidthDigitsAreFolded() {
            QuestionSignature full = QuestionSignature.of("年假上限是１５天吗？");
            QuestionSignature half = QuestionSignature.of("年假上限是15天吗？");

            assertThat(full.storageKey()).isEqualTo(half.storageKey());
            assertThat(full.numbers()).containsExactly("15");
        }

        @Test
        @DisplayName("不做同义归一：「五十万」与「500000」是两条不同的提问")
        void synonymNormalizationIsDeliberatelyAbsent() {
            assertThat(QuestionSignature.of("合同金额超过五十万")
                    .compatibleWith(QuestionSignature.of("合同金额超过500000")))
                    .as("同义归一需要语言知识，猜错了会把两条不同提问合并 —— 那不是保守，是系统性的错误")
                    .isFalse();
        }

        @Test
        @DisplayName("空提问直接拒绝构造")
        void blankQuestionIsRejected() {
            assertThatThrownBy(() -> QuestionSignature.of("   "))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("硬否决")
    class Guard {

        @Test
        @DisplayName("数字不同即否决，哪怕句式完全一样")
        void differentNumbersAreRejected() {
            QuestionSignature small = QuestionSignature.of("合同金额超过 50 万元需要谁签字？");
            QuestionSignature large = QuestionSignature.of("合同金额超过 500 万元需要谁签字？");

            assertThat(small.numbers()).containsExactly("50");
            assertThat(large.numbers()).containsExactly("500");
            assertThat(small.compatibleWith(large)).isFalse();
        }

        @Test
        @DisplayName("小数与整数不会被归一化混为一谈")
        void decimalAndIntegerStayDistinct() {
            QuestionSignature decimal = QuestionSignature.of("突发流量允许 1.5 倍峰值吗？");
            QuestionSignature integer = QuestionSignature.of("突发流量允许 15 倍峰值吗？");

            assertThat(decimal.numbers()).containsExactly("1.5");
            assertThat(integer.numbers()).containsExactly("15");
            // 归一化会删掉小数点，所以两者的归一化文本相同 —— 正因为如此，
            // 存储键必须把数字字面量一起编进去，否则它们会撞进同一个槽位。
            assertThat(decimal.normalized()).isEqualTo(integer.normalized());
            assertThat(decimal.storageKey()).isNotEqualTo(integer.storageKey());
            assertThat(decimal.compatibleWith(integer)).isFalse();
        }

        @Test
        @DisplayName("拉丁词不同即否决：Token 与密码不是一回事")
        void differentLatinTermsAreRejected() {
            QuestionSignature a = QuestionSignature.of("Token 的有效期是多久？");
            QuestionSignature b = QuestionSignature.of("密码的有效期是多久？");

            assertThat(a.latin()).containsExactly("token");
            assertThat(b.latin()).isEmpty();
            assertThat(a.compatibleWith(b)).isFalse();
        }

        @Test
        @DisplayName("拉丁词顺序不同不构成否决")
        void latinOrderDoesNotMatter() {
            QuestionSignature a = QuestionSignature.of("QPS token 上限是多少");
            QuestionSignature b = QuestionSignature.of("token QPS 上限是多少");

            assertThat(a.compatibleWith(b)).isTrue();
        }

        @Test
        @DisplayName("同一句话的数字从「一二三」换成了阿拉伯数字 -> 被认为不同")
        void chineseNumeralsAreNotFolded() {
            // 这是刻意的保守：不做同义归一的必然结果。写成测试是为了让"为什么这条没命中"
            // 这个问题有确切答案，而不是靠人回忆设计意图。
            assertThat(QuestionSignature.of("支持 1000 QPS")
                    .compatibleWith(QuestionSignature.of("支持一千 QPS")))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("存储键与重叠度")
    class KeyAndOverlap {

        @Test
        @DisplayName("存储键是定长十六进制摘要，不随原文长度增长")
        void storageKeyIsFixedLength() {
            String shortKey = QuestionSignature.of("年假上限是多少天？").storageKey();
            String longKey = QuestionSignature.of(
                    "合同金额超过 50 万元需要谁签字？开放接口的默认配额是多少？另外突发流量怎么办？").storageKey();

            assertThat(shortKey).hasSize(64).matches("[0-9a-f]+");
            assertThat(longKey).hasSize(64);
            assertThat(shortKey).isNotEqualTo(longKey);
        }

        @Test
        @DisplayName("重叠度：短句被长句完全包住时接近 1")
        void overlapMeasuresContainment() {
            QuestionSignature shortOne = QuestionSignature.of("年假上限是多少天？");
            QuestionSignature longOne = QuestionSignature.of("年假上限是多少天？另外出差住宿费标准是多少？");

            assertThat(shortOne.overlapWith(longOne)).isGreaterThan(0.9d);
            assertThat(shortOne.overlapWith(QuestionSignature.of("今天天气怎么样？"))).isZero();
        }
    }
}
