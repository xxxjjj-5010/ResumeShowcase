package com.agenthub.app.cache;

import com.agenthub.app.kb.InMemoryKnowledgeCorpus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 提问的"指纹" —— 语义缓存用来判断两条提问<b>是不是在问同一件事</b>。
 *
 * <h2>为什么不能只用余弦相似度</h2>
 * 余弦相似度回答的是"两句话有多像"，而缓存需要的是"两条提问的答案能不能互换"。
 * 这两个问题不等价，且差距是<b>灾难性</b>的：把 B 的答案当 A 的答案返回，
 * 用户看到的是一段语气笃定、格式完整、内容完全错误的制度条文 ——
 * 比"没有缓存、老老实实算一遍"坏得多。缓存命中错误的代价不对称，
 * 所以判定必须比"像"更严。
 *
 * <p>本项目语料里就有一个现成的反例，而且是评测集里的正式用例：
 * <pre>
 *   iso-001  tenant-a  「出差住宿费标准是多少？」 → 一线城市 600 元每晚
 *   iso-002  tenant-b  「出差住宿费标准是多少？」 → 统一上限 350 元每晚
 * </pre>
 * 两句话<b>逐字相同</b>、余弦相似度 1.0，答案却相反。靠相似度永远拦不住这个，
 * 只能靠 scope 隔离（见 {@code SemanticCache} 的实现）。
 *
 * <h2>三层判据，各拦一类错</h2>
 * <table border="1">
 *   <tr><th>判据</th><th>拦的是什么</th><th>例子</th></tr>
 *   <tr><td>{@code normalized} 完全相同</td>
 *       <td>纯形式差异（标点、空白、大小写、全角数字）</td>
 *       <td>「年假上限是多少天？」=「年假上限是多少天」</td></tr>
 *   <tr><td>数字集合相同</td>
 *       <td><b>问的是不同阈值</b> —— 制度类问答里数字就是答案本身</td>
 *       <td>「5000 元以上要复核吗」≠「2000 元以上要复核吗」</td></tr>
 *   <tr><td>拉丁词集合相同</td>
 *       <td>实体/术语不同（本语料里大量专有名词是拉丁词）</td>
 *       <td>「Token 有效期」≠「密码有效期」</td></tr>
 * </table>
 *
 * <p>后两条是<b>硬否决</b>：任一条不满足，余弦再高也不命中。
 * 它们的成本是一次集合比较（纳秒级），换掉的是"缓存给出错误答案"这个类别的问题。
 *
 * <h2>归一化的边界：只做形式归一，不做同义归一</h2>
 * 「五十万」与「500000」不做等价处理。同义归一需要语言知识，
 * 而"猜错了同义关系"会直接把两条不同提问合并成一条 ——
 * 那是把误命中的风险从偶发变成系统性。数字只做<b>全角转半角</b>这一件确定的事。
 *
 * @param normalized   形式归一后的文本（小写、去空白与标点、全角数字转半角）
 * @param numbers      文本中出现的数字字面量（保留小数形式），有序
 * @param latin        文本中出现的拉丁词（仅含字母的连续段），有序（用于稳定比较）
 * @param contentTokens 中文二元组 + 拉丁词（与检索侧同一套切分），供上层做重叠度观察
 */
public record QuestionSignature(String normalized,
                                List<String> numbers,
                                List<String> latin,
                                Set<String> contentTokens) {

    public QuestionSignature {
        if (normalized == null || normalized.isBlank()) {
            throw new IllegalArgumentException("normalized 不能为空");
        }
        numbers = numbers == null ? List.of() : List.copyOf(numbers);
        latin = latin == null ? List.of() : List.copyOf(latin);
        contentTokens = contentTokens == null ? Set.of() : Set.copyOf(contentTokens);
    }

    /** 从提问原文构造。 */
    public static QuestionSignature of(String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        // 全角数字先转半角。只做这一件确定的事，不做"五十万 -> 500000"这类猜测。
        String halfWidth = foldFullWidthDigits(question);
        String normalized = normalize(halfWidth);
        return new QuestionSignature(
                normalized,
                extractNumbers(halfWidth),
                // 拉丁词从<b>保留空白</b>的原文提取。归一化会删掉所有空白，
                // 于是「QPS token 上限」会被粘成「qpstoken」—— 一个词而不是两个，
                // 与「token QPS 上限」的指纹就不再相等。这类缺陷只在
                // "两句话用了同一批词、只是顺序或空格不同"时暴露，单测不写就发现不了。
                extractLatin(halfWidth),
                Set.copyOf(InMemoryKnowledgeCorpus.contentTokens(normalized)));
    }

    /**
     * 是否<b>允许</b>进入相似度比较。返回 false 表示"这两条提问问的不是同一件事，
     * 无论余弦多高都不能互换答案"。
     *
     * <p>注意语义：本方法只做否决，不做确认。通过它只是"可以考虑命中"，
     * 真正是否命中还要过相似度阈值。
     */
    public boolean compatibleWith(QuestionSignature other) {
        return other != null
                && numbers.equals(other.numbers)
                && latin.equals(other.latin);
    }

    /** 是否只是形式差异（归一化后逐字相同）。这是缓存的快路径判据。 */
    public boolean sameTextAs(QuestionSignature other) {
        return other != null && normalized.equals(other.normalized);
    }

    /**
     * 存储键：归一化文本 + 数字字面量的摘要。
     *
     * <p>为什么要把数字也编进去：归一化会删掉标点，于是「1.5 倍」与「15 倍」
     * 归一化后都是 {@code 15倍}，只用文本做键会让两条不同提问撞进同一个槽位。
     * 用 SHA-256 而不是 {@code String.hashCode()}：后者只有 32 位，
     * 几千条缓存条目下就存在可计算的碰撞概率，而缓存碰撞的表现是"随机答错"。
     *
     * <p>真正返回答案之前，仍会用 {@link #sameTextAs} 复核一次 ——
     * 摘要是为了定长键，不是为了代替比较。
     */
    public String storageKey() {
        String material = normalized + "\u0000" + String.join(",", numbers);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制实现的算法，走不到这里；转成运行时异常而不是静默降级，
            // 因为"降级成弱哈希"会让缓存悄悄变得可能答错。
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    // ------------------------------------------------------------------

    /**
     * 形式归一：转小写、丢弃空白与标点，只保留字母、数字与汉字。
     *
     * <p>丢掉标点是安全的 —— 它不携带"问的是哪件事"的信息；
     * 丢掉空白也一样。除此之外一个字符都不动。
     */
    private static String normalize(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (i < text.length() && isKeepable(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static boolean isKeepable(char c) {
        return Character.isLetterOrDigit(c) || isCjk(c);
    }

    /** 提取数字字面量，保留小数形式。有序 + 去重，便于稳定比较。 */
    private static List<String> extractNumbers(String text) {
        Set<String> out = new TreeSet<>();
        int i = 0;
        while (i < text.length()) {
            if (!Character.isDigit(text.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            while (i < text.length() && Character.isDigit(text.charAt(i))) {
                i++;
            }
            // 小数点后紧跟数字才算小数的一部分，避免把句末的"."吞进来
            if (i + 1 < text.length() && text.charAt(i) == '.' && Character.isDigit(text.charAt(i + 1))) {
                i++;
                while (i < text.length() && Character.isDigit(text.charAt(i))) {
                    i++;
                }
            }
            out.add(text.substring(start, i));
        }
        return List.copyOf(out);
    }

    /**
     * 提取拉丁词。用有序集合，让「a B」与「b A」判为相同。
     *
     * <p>只保留<b>含字母</b>的连续段：纯数字段已经由 {@link #numbers()} 覆盖，
     * 两处都记会让同一条约束被表达两遍 —— 而它们迟早会因为某次改动而不一致。
     *
     * @param text 应当是<b>未归一化</b>的原文，理由见 {@link #of(String)}
     */
    private static List<String> extractLatin(String text) {
        Set<String> out = new TreeSet<>();
        StringBuilder run = new StringBuilder();
        String lower = text.toLowerCase();
        for (int i = 0; i <= lower.length(); i++) {
            char c = i < lower.length() ? lower.charAt(i) : ' ';
            if (c < 128 && Character.isLetterOrDigit(c)) {
                run.append(c);
            } else {
                if (run.length() > 0) {
                    String token = run.toString();
                    if (containsLetter(token)) {
                        out.add(token);
                    }
                    run.setLength(0);
                }
            }
        }
        return List.copyOf(out);
    }

    private static boolean containsLetter(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (Character.isLetter(token.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 全角数字 ０-９（U+FF10..U+FF19）转半角。中文输入法下这是最常见的"看起来一样但编码不同"。 */
    private static String foldFullWidthDigits(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\uFF10' && c <= '\uFF19') {
                sb.append((char) ('0' + (c - '\uFF10')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }

    /** 便于报告里展示：只保留可读部分。 */
    public String describe() {
        return "normalized=" + normalized
                + " numbers=" + numbers
                + " latin=" + latin
                + " tokens=" + new HashSet<>(contentTokens).size();
    }

    /**
     * 重叠度：内容词条的交集占较小一方的比例。
     *
     * <p>与余弦的区别：余弦会被"两边各自多出来的词"稀释，而这里只问
     * "短的那句是不是被长的完全包住了"。用于观察（报告里打印），
     * 也用于排查"为什么这条没命中" —— 没有它，标定阈值时只能靠猜。
     */
    public double overlapWith(QuestionSignature other) {
        if (other == null || contentTokens.isEmpty() || other.contentTokens.isEmpty()) {
            return 0d;
        }
        Set<String> smaller = contentTokens.size() <= other.contentTokens.size()
                ? contentTokens : other.contentTokens;
        Set<String> larger = smaller == contentTokens ? other.contentTokens : contentTokens;
        int shared = 0;
        for (String token : smaller) {
            if (larger.contains(token)) {
                shared++;
            }
        }
        return (double) shared / smaller.size();
    }
}
