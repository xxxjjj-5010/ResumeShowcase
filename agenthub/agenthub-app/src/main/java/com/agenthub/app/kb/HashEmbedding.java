package com.agenthub.app.kb;

import com.agenthub.core.rag.EmbeddingModel;

import java.util.ArrayList;
import java.util.List;

/**
 * 确定性哈希向量化 —— 真实 embedding 模型的<b>离线替身</b>。
 *
 * <h2>它存在的理由</h2>
 * 生产环境这个位置应该是 {@code text-embedding-3-large} 之类。但只要接真模型，
 * 就有三个东西必然跟着进来：API Key、网络、按量计费。结果是
 * 「改一行切分策略想验证效果」这件事，变成了"先配 Key、再等 200ms 一次的网络往返、
 * 再为一堆重复请求付钱"，而且测试从此不能离线跑。
 *
 * <p>所以这里用哈希做一个<b>行为等价</b>的替身：同样是把文本映射成稠密向量、
 * 同样用余弦相似度衡量相近程度、同样满足"语义相近的文本向量夹角小"这一条
 * <b>在本语料上</b>成立（因为它本质上做的是词面重叠加权）。
 * 它抓不住真正同义不同词的语义鸿沟 —— 这正是它<b>只能</b>用于开发与测试、
 * 上线必须换成真模型的原因，两者都不是"可以凑合"的取舍。
 *
 * <h2>三个刻意选择</h2>
 * <ul>
 *   <li><b>双哈希定位置 + 定符号</b>：只用一个哈希时，不同词落到同一维会直接相加，
 *       大量碰撞后互相抵消，相似度会退化成噪声。让第二个哈希决定正负号，
 *       碰撞的期望贡献接近 0 而不是必然的"叠加噪声"。</li>
 *   <li><b>中文按字 + 相邻字二元组</b>：只按字会把"订单"和"单单"这类组合看成相近；
 *       加上二元组后"订单"这个词的整体性被保留，词面匹配的区分度明显变好。</li>
 *   <li><b>向量归一化</b>：余弦相似度不需要模长，先归一化可以让点积直接等于余弦，
 *       省掉每次比较时的除法。</li>
 * </ul>
 */
public final class HashEmbedding {

    /** 向量维度。256 对演示语料足够，碰撞率与内存开销的折中。 */
    public static final int DIM = 256;

    private HashEmbedding() {
    }

    /** 把文本编码成 L2 归一化的稠密向量。同一输入永远得到同一结果。 */
    public static float[] embed(String text) {
        float[] vector = new float[DIM];
        for (String token : tokens(text)) {
            int hash = token.hashCode();
            int index = Math.floorMod(hash, DIM);
            float sign = ((hash >>> 16) & 1) == 0 ? 1f : -1f;
            vector[index] += sign;
        }
        double sumOfSquares = 0d;
        for (float v : vector) {
            sumOfSquares += v * (double) v;
        }
        if (sumOfSquares > 0d) {
            float norm = (float) Math.sqrt(sumOfSquares);
            for (int i = 0; i < DIM; i++) {
                vector[i] /= norm;
            }
        }
        return vector;
    }

    /**
     * 两个已归一化向量的余弦相似度（即点积）。
     *
     * <p>转发到 {@link EmbeddingModel#cosine} —— 向量数学只保留一份实现。
     * 这里保留同名静态方法是为了不动既有调用点（检索、标定、单测都在用）。
     */
    public static double cosine(float[] a, float[] b) {
        return EmbeddingModel.cosine(a, b);
    }

    /**
     * 分词：中文切成单字 + 相邻二元组，拉丁字母与数字按连续段切词。
     *
     * <p>不引第三方分词器是刻意的：这里的定位是"离线替身"，
     * 多一个依赖就多一份与真实环境的差异，而差异正是替身最危险的地方。
     */
    public static List<String> tokens(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return tokens;
        }
        String lower = text.toLowerCase();
        StringBuilder latin = new StringBuilder();
        char previousCjk = 0;

        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (isCjk(c)) {
                latin.setLength(0);
                tokens.add(String.valueOf(c));
                if (previousCjk != 0) {
                    tokens.add(new String(new char[]{previousCjk, c}));
                }
                previousCjk = c;
            } else if (Character.isLetterOrDigit(c)) {
                latin.append(c);
                previousCjk = 0;
            } else {
                if (latin.length() > 0) {
                    tokens.add(latin.toString());
                    latin.setLength(0);
                }
                previousCjk = 0;
            }
        }
        if (latin.length() > 0) {
            tokens.add(latin.toString());
        }
        return tokens;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }
}
