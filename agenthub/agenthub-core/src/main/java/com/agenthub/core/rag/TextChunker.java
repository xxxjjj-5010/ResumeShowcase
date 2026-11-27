package com.agenthub.core.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文本分块器 —— 语义边界优先，重叠窗口兜底，并保留原文偏移。
 *
 * <h2>为什么不能按固定字数硬切</h2>
 * 最常见的反例是一张 Markdown 表格，或者一句"乙方应在收到通知后 30 日内（含第 30 日）
 * 以书面形式答复甲方"。按 800 字硬切，切点落在这句话中间，两条 chunk 各自语义都不完整；
 * 向量化之后，两条的向量都偏离原意，检索时双双落榜 —— 分块质量直接决定 RAG 的召回上限，
 * 这是整条链路里最难在后期补救的一环。
 *
 * <h2>三级切分 + 一次回退</h2>
 * <ol>
 *   <li><b>段落</b>：空行是最强的语义边界，优先在段落间切。</li>
 *   <li><b>句子</b>：段落超长时退到句末标点（{@code 。！？；;!?}）与换行处切。</li>
 *   <li><b>智能硬切</b>：单句仍然超长时（合同、代码、无标点长串）才硬切，
 *       且切点会从上限位置<b>向前回退</b>找最近的逗号/顿号/分号，避免切断词语。</li>
 * </ol>
 * <b>一次回退</b>：如果装出来的块小于 {@code minChunkChars}，且后面还有内容，
 * 就放弃本块的 overlap 前缀重装一次，尽量把下一段并进来。宁可少一点上下文重叠，
 * 也不要产出"## 第三章"这种只有 7 个字、向量毫无信息量的碎片块。
 *
 * <h2>偏移量约定</h2>
 * {@code startOffset/endOffset} 指向<b>原文（经 {@link #normalize} 规范化后）中该块的核心区间，
 * 不含 overlap 前缀</b>。这是刻意的：检索命中的是块的核心内容，引用回链应该指向那里，
 * 而不是指向重复的上一块尾巴。调用方若需要把偏移映射回自己手里的字符串，
 * 必须先对同一份字符串调用 {@link #normalize}。
 *
 * <p>本类无状态、可并发调用，全部方法为静态纯函数。
 */
public final class TextChunker {

    /** 默认单块上限。中文约 800 字≈ 600~900 token，是"信息量够"与"不稀释向量"的常见平衡点。 */
    public static final int DEFAULT_MAX_CHARS = 800;

    /** 默认重叠窗口。约 15% 的重叠能覆盖"答案横跨切点"的情况，又不会让存储膨胀太多。 */
    public static final int DEFAULT_OVERLAP_CHARS = 120;

    /** 默认最小块。低于这个长度就触发上面说的"放弃 overlap 重装"回退。 */
    public static final int DEFAULT_MIN_CHUNK_CHARS = 200;

    /** 段落边界：一个换行 + 任意空白 + 至少一个换行。 */
    private static final Pattern PARAGRAPH_BREAK = Pattern.compile("\\n\\s*\\n+");

    /**
     * 句子边界。两段零宽断言：
     * <ul>
     *   <li>紧跟在中英文句末标点或换行之后（含标点，切点在其后）；</li>
     *   <li>英文句点之后紧跟空白（{@code (?=\\s)} 保证 {@code 3.14}、{@code v1.0.0} 不被切开）。</li>
     * </ul>
     */
    private static final Pattern SENTENCE_BOUNDARY =
            Pattern.compile("(?<=[。！？；;!?\\n])|(?<=\\.)(?=\\s)");

    /** 硬切时的回退断点字符。中英文都覆盖：中文靠顿号逗号，英文靠空格与右括号。 */
    private static final String SOFT_CUT_CHARS = "，,、；;：:）) \t";

    /** 硬切回退搜索的下界：最多向前找 40% 的位置，否则切点会退得太远导致块严重偏小。 */
    private static final double SOFT_CUT_LOOKBACK_RATIO = 0.4d;

    private TextChunker() {
    }

    /** 用默认参数分块。 */
    public static List<Chunk> split(String rawText) {
        return split(rawText, ChunkOptions.defaults());
    }

    /**
     * 分块主入口。
     *
     * @param rawText 原始文本；{@code null}/空白返回空列表
     * @param options 分块参数
     * @return 按出现顺序排列的块，索引从 0 连续
     */
    public static List<Chunk> split(String rawText, ChunkOptions options) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        if (options == null) {
            throw new IllegalArgumentException("options must not be null");
        }
        String text = normalize(rawText);
        List<Span> atoms = toAtoms(text, options);
        if (atoms.isEmpty()) {
            return List.of();
        }

        List<Chunk> chunks = new ArrayList<>();
        String previousText = null;
        int index = 0;
        int i = 0;
        while (i < atoms.size()) {
            int coreStart = atoms.get(i).start();

            // overlap 不得把首原子挤出上限 —— 否则块长会突破 maxChars，破坏不变量
            String overlap = "";
            if (previousText != null && options.overlapChars() > 0) {
                int room = options.maxChars() - atoms.get(i).length();
                int want = Math.max(0, Math.min(options.overlapChars(), Math.min(previousText.length(), room)));
                if (want > 0) {
                    overlap = tailSnapped(previousText, want);
                }
            }

            int next = packTo(atoms, i, options.maxChars() - overlap.length());

            // 回退：块太小且后面还有原子 -> 丢掉 overlap 重装，尽量并进下一段
            if (!overlap.isEmpty()) {
                int coreLen = atoms.get(next - 1).end() - coreStart;
                if (coreLen < options.minChunkChars() && next < atoms.size()) {
                    int retry = packTo(atoms, i, options.maxChars());
                    if (retry > next) {
                        overlap = "";
                        next = retry;
                    }
                }
            }

            int coreEnd = atoms.get(next - 1).end();
            String core = text.substring(coreStart, coreEnd);

            chunks.add(new Chunk(index++, overlap + core, coreStart, coreEnd, overlap.length()));
            previousText = overlap + core;
            i = next;
        }
        return List.copyOf(chunks);
    }

    /**
     * 文本规范化：统一换行符、去掉零宽字符。
     *
     * <p>必须先规范化再切分，否则偏移量在 {@code \r\n} 与 {@code \n} 混排的文本上会错位 ——
     * 而 Word 复制出来的文本几乎总是 {@code \r\n}。
     */
    public static String normalize(String rawText) {
        if (rawText == null) {
            return "";
        }
        return rawText
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\uFEFF", "");
    }

    // ---------- 原子（切分的最小语义单元） ----------

    /**
     * 生成原子列表：段落 -> 句子 -> 硬切。
     *
     * <p>每个原子保证长度 {@code <= maxChars}，这是后面 pack 逻辑成立的前提。
     */
    private static List<Span> toAtoms(String text, ChunkOptions options) {
        List<Span> atoms = new ArrayList<>();
        for (Span paragraph : paragraphSpans(text)) {
            if (paragraph.length() <= options.maxChars()) {
                atoms.add(paragraph);
                continue;
            }
            for (Span sentence : sentenceSpans(text, paragraph)) {
                if (sentence.length() <= options.maxChars()) {
                    atoms.add(sentence);
                } else {
                    atoms.addAll(hardSplits(text, sentence, options.maxChars()));
                }
            }
        }
        return atoms;
    }

    private static List<Span> paragraphSpans(String text) {
        List<Span> spans = new ArrayList<>();
        Matcher m = PARAGRAPH_BREAK.matcher(text);
        int cursor = 0;
        while (m.find()) {
            addTrimmed(spans, text, cursor, m.start());
            cursor = m.end();
        }
        addTrimmed(spans, text, cursor, text.length());
        return spans;
    }

    private static List<Span> sentenceSpans(String text, Span paragraph) {
        String sub = text.substring(paragraph.start(), paragraph.end());
        List<Span> spans = new ArrayList<>();
        Matcher m = SENTENCE_BOUNDARY.matcher(sub);
        int cursor = 0;
        while (m.find()) {
            if (m.end() > cursor) {
                addTrimmed(spans, text, paragraph.start() + cursor, paragraph.start() + m.end());
                cursor = m.end();
            }
        }
        addTrimmed(spans, text, paragraph.start() + cursor, paragraph.end());
        return spans;
    }

    /**
     * 硬切超长句：每次在上限位置向前回退到最近的软断点。
     *
     * <p>回退幅度限制在 {@code limit * 0.4} 以内 —— 否则遇到一整段没有标点的文本时，
     * 回退会一路退到块首，产出大量 1 个字符的块。退不到就按上限硬切，此时语义必然受损，
     * 但至少保住"块长有界"这条更重要的性质。
     */
    private static List<Span> hardSplits(String text, Span span, int limit) {
        List<Span> out = new ArrayList<>();
        int cursor = span.start();
        int floor = span.start() + (int) (limit * SOFT_CUT_LOOKBACK_RATIO);
        while (span.end() - cursor > limit) {
            int cut = smartCut(text, cursor + limit, Math.max(floor, cursor + 1));
            addTrimmed(out, text, cursor, cut);
            cursor = cut;
            while (cursor < span.end() && Character.isWhitespace(text.charAt(cursor))) {
                cursor++;
            }
        }
        addTrimmed(out, text, cursor, span.end());
        return out;
    }

    /** 从 {@code from} 向前找最近的软断点（返回断点后一位）；找不到返回 {@code from}。 */
    private static int smartCut(String text, int from, int lowBound) {
        for (int i = from - 1; i >= lowBound; i--) {
            if (SOFT_CUT_CHARS.indexOf(text.charAt(i)) >= 0) {
                return i + 1;
            }
        }
        return from;
    }

    // ---------- 装配 ----------

    /**
     * 从 {@code from} 开始贪心装载原子，返回下一个未消费的原子下标。
     *
     * <p>装出去的块长度按"首原子起点 ~ 末原子终点"计算，这样原子之间的原始空白（含段落空行）
     * 会被完整保留在块里 —— 段落结构对模型理解层级很关键，不该在装配时丢掉。
     *
     * <p>第一个原子<i>无论多大都一定装进去</i>：原子已保证 {@code <= maxChars}，
     * 而 budget 由调用方预留了 overlap 的余量，所以不会越界。
     */
    private static int packTo(List<Span> atoms, int from, int budget) {
        int start = atoms.get(from).start();
        int j = from + 1;
        while (j < atoms.size() && atoms.get(j).end() - start <= budget) {
            j++;
        }
        return j;
    }

    /**
     * 取上一块末尾 {@code want} 个字符作为重叠前缀，并<b>向前对齐到句首</b>。
     *
     * <p>直接硬取尾巴会得到一个从半句话开始的片段，它在下一块里既读不通、也会污染向量。
     * 因此从 {@code len - want} 处向后找第一个句末标点，从其后开始取；找不到才退回硬取。
     */
    private static String tailSnapped(String previous, int want) {
        int from = Math.max(0, previous.length() - want);
        for (int i = from; i < previous.length(); i++) {
            char c = previous.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '!' || c == '?' || c == '\n') {
                int start = i + 1;
                if (start < previous.length() && Character.isWhitespace(previous.charAt(start))) {
                    start++;
                }
                if (previous.length() - start > 0 && previous.length() - start <= want) {
                    return previous.substring(start);
                }
                break;
            }
        }
        return previous.substring(from);
    }

    private static void addTrimmed(List<Span> out, String text, int start, int end) {
        int s = start;
        int e = end;
        while (s < e && Character.isWhitespace(text.charAt(s))) {
            s++;
        }
        while (e > s && Character.isWhitespace(text.charAt(e - 1))) {
            e--;
        }
        if (e > s) {
            out.add(new Span(s, e));
        }
    }

    /** 原文中的一段区间。 */
    private record Span(int start, int end) {

        int length() {
            return end - start;
        }
    }

    /**
     * 分块参数。
     *
     * @param maxChars      单块长度上限（含 overlap 前缀），硬约束
     * @param overlapChars  相邻块的重叠字符数上限
     * @param minChunkChars 块核心长度低于该值时，触发"放弃 overlap 重装"回退
     */
    public record ChunkOptions(int maxChars, int overlapChars, int minChunkChars) {

        public ChunkOptions {
            if (maxChars <= 0) {
                throw new IllegalArgumentException("maxChars must be positive");
            }
            if (overlapChars < 0) {
                throw new IllegalArgumentException("overlapChars must not be negative");
            }
            // 重叠超过一半，相邻块会高度重复，检索结果会被同一段内容霸榜
            if (overlapChars * 2 >= maxChars) {
                throw new IllegalArgumentException(
                        "overlapChars 不得超过 maxChars 的一半，否则相邻块几乎重复: overlapChars="
                                + overlapChars + ", maxChars=" + maxChars);
            }
            if (minChunkChars < 0) {
                throw new IllegalArgumentException("minChunkChars must not be negative");
            }
        }

        public static ChunkOptions defaults() {
            return new ChunkOptions(DEFAULT_MAX_CHARS, DEFAULT_OVERLAP_CHARS, DEFAULT_MIN_CHUNK_CHARS);
        }

        public static ChunkOptions of(int maxChars) {
            if (maxChars <= 0) {
                throw new IllegalArgumentException("maxChars must be positive");
            }
            // overlap 按比例缩放，保持"小文档小块、大文档大块"时的重叠手感一致；
            // 再收敛到合法区间，避免 maxChars 很小时自己触发上面那条"重叠过半"校验
            int overlap = Math.max(1, maxChars / 7);
            while (overlap > 0 && overlap * 2 >= maxChars) {
                overlap--;
            }
            return new ChunkOptions(maxChars, overlap, Math.max(1, maxChars / 4));
        }
    }

    /**
     * 一个分块。
     *
     * @param index       序号，从 0 开始
     * @param text        块的完整文本（= overlap 前缀 + 核心内容），这是要被向量化的内容
     * @param startOffset 核心内容在规范化原文中的起始下标（不含 overlap）
     * @param endOffset   核心内容在规范化原文中的结束下标（不含）
     * @param overlapChars 本块开头的 overlap 前缀长度；为 0 表示无重叠
     */
    public record Chunk(int index, String text, int startOffset, int endOffset, int overlapChars) {

        /** 核心内容（去掉 overlap 前缀）。引用回链与高亮应基于它。 */
        public String coreText() {
            return text.substring(overlapChars);
        }

        /** 核心内容长度。 */
        public int coreLength() {
            return text.length() - overlapChars;
        }
    }
}
