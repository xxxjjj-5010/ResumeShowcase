package com.tradehub.domain.storage;

/**
 * 对象键的构造与校验 —— 全工程生成对象键的<b>唯一</b>入口。
 *
 * <h2>为什么键必须经过校验，而不是"拼字符串而已"</h2>
 * 对象键最终会变成两样东西：一条发往存储服务的请求路径，和一个<b>发给用户</b>的预签名 URL。
 * 只要键里混进调用方可控的字符，这两处都会出问题：
 * <pre>
 *   invoice/../../etc/passwd      → 预签名 URL 的路径段被解释成"往上跳"，
 *                                   而签名是按"原样键"算的，于是链接指向别处
 *   invoice/%2e%2e%2fsecret       → 双重编码绕过上游的字符串检查
 *   invoice/订单 12.json           → 未编码的非 ASCII 进入 URL，取决于客户端怎么转义，
 *                                   而签名对"原样字节"负责 —— 结果是一半客户端 403
 * </pre>
 * 这三种在"拼字符串"的写法下都看不出来，症状要到"某个用户的下载链接时好时坏"才暴露。
 *
 * <h2>规则（白名单，而不是黑名单）</h2>
 * <ul>
 *   <li>整键非空、总长 ≤ {@value #MAX_KEY_LENGTH}；</li>
 *   <li>以 {@code /} 分段，<b>不允许</b>空段（即不允许前导 / 尾随 / 连续斜杠）；</li>
 *   <li>每个段只能含 {@code [A-Za-z0-9._-]}，长度 ≤ {@value #MAX_SEGMENT_LENGTH}；</li>
 *   <li>段不允许是 {@code .} 或 {@code ..}；</li>
 *   <li>反斜杠一律拒绝（Windows 客户端会把 {@code \} 当分隔符，于是"一个键"在两边是"两个路径"）。</li>
 * </ul>
 * 白名单的代价是"中文文件名用不了" —— 这是<b>刻意</b>的：本工程的对象键是
 * {@code invoice/<订单号>.json} 这类<b>由服务端生成</b>的标识符，不是用户上传的原始文件名。
 * 用户看到的文件名走 Content-Disposition，与该键无关。
 *
 * <h2>为什么这些常量是公开的</h2>
 * 对账文件、发票、售后凭证三个前缀是<b>业务契约</b>的一部分（排障时要按前缀在桶里找东西），
 * 而不是实现细节。测试与自检端点也要按前缀分类，所以不藏起来。
 */
public final class ObjectKeys {

    /** 电子发票。 */
    public static final String PREFIX_INVOICE = "invoice";

    /** 售后凭证（用户上传的图片 / 附件）。 */
    public static final String PREFIX_AFTER_SALES = "after-sales";

    /** 对账文件（定时对账每轮的结论归档）。 */
    public static final String PREFIX_RECONCILIATION = "reconciliation";

    static final int MAX_KEY_LENGTH = 512;
    static final int MAX_SEGMENT_LENGTH = 128;

    private ObjectKeys() {
    }

    /**
     * 电子发票的键：{@code invoice/<订单号>.json}。
     *
     * <p>一个订单<b>一个</b>键（而不是"每次开票加个序号"）：发票是订单的派生视图，
     * 重开发票应当覆盖同一份，而不是在桶里堆出 {@code ...-2.json}、{@code ...-3.json}
     * 三份内容几乎一样、只有时间戳不同的对象 —— 那样"这个订单到底以哪份发票为准"
     * 会变成一个要人工判断的问题。
     */
    public static String invoice(String orderId) {
        return validate(PREFIX_INVOICE + "/" + segment(orderId, "orderId") + ".json");
    }

    /** 售后凭证的键：{@code after-sales/<订单号>/<凭证号>}。凭证号由服务端生成。 */
    public static String afterSalesEvidence(String orderId, String evidenceId) {
        return validate(PREFIX_AFTER_SALES + "/" + segment(orderId, "orderId")
                + "/" + segment(evidenceId, "evidenceId"));
    }

    /**
     * 对账文件的键：{@code reconciliation/<日期>/<轮次号>.json}。
     *
     * <p>按日期分层（而不是全平铺在一个前缀下）：对账文件是<b>会一直积累</b>的东西，
     * 一天几十轮、一年就是上万份。平铺会让"把这个月的对账文件打包给我"这件事
     * 退化成"先列出全部再过滤"。
     */
    public static String reconciliationReport(String date, String runId) {
        return validate(PREFIX_RECONCILIATION + "/" + segment(date, "date")
                + "/" + segment(runId, "runId") + ".json");
    }

    /**
     * 校验一个对象键是否合法；合法则原样返回。
     *
     * <p>返回而不是返回 {@code void}，是为了让调用点能写成
     * {@code storage.put(ObjectKeys.validate(k), ...)} 或
     * {@code String key = ObjectKeys.validate(raw);} —— 让"校验发生了"这件事在调用点可见。
     * 真实现（{@code MinioObjectStorage}）内部也会再校验一次：端口是契约，
     * 但一个能被绕过的契约等于没有契约。
     *
     * @throws IllegalArgumentException 键为空 / 超长 / 含空段 / 含非法字符 / 含 {@code .} 或 {@code ..} 段
     */
    public static String validate(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("object key must not be blank");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "object key too long (" + key.length() + " > " + MAX_KEY_LENGTH + "): " + brief(key));
        }
        if (key.indexOf('\\') >= 0) {
            // 反斜杠不报"非法字符"，单独报：它的危险是"同一个键在两边的路径语义不同"，
            // 而不是"某个字符不被允许"。
            throw new IllegalArgumentException(
                    "object key must not contain a backslash（Windows 客户端会把它当路径分隔符）: " + brief(key));
        }
        if (key.startsWith("/") || key.endsWith("/")) {
            throw new IllegalArgumentException(
                    "object key must not start or end with '/': " + brief(key));
        }
        // split 用 -1 保留尾随空串，否则 "a//" 会被拆成 ["a"] 而漏掉空段。
        String[] segments = key.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("object key must not contain an empty segment ('//'): " + brief(key));
            }
            if (".".equals(segment) || "..".equals(segment)) {
                // 路径穿越的唯一入口。整段相等而不是 contains("..")：
                // 文件名 "report..final.json" 是合法的，把它一起拒掉是误伤。
                throw new IllegalArgumentException("object key must not contain a '.' or '..' segment: " + brief(key));
            }
            if (segment.length() > MAX_SEGMENT_LENGTH) {
                throw new IllegalArgumentException("object key segment too long ('" + brief(segment) + "')");
            }
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (!isAllowed(c)) {
                    throw new IllegalArgumentException("object key contains a disallowed character '"
                            + c + "' (allowed: A-Z a-z 0-9 . _ -) in: " + brief(key));
                }
            }
        }
        return key;
    }

    /** 单段（订单号 / 凭证号 / 日期 / 轮次号）的校验：不允许斜杠、不允许穿越、字符白名单。 */
    private static String segment(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        String trimmed = value.trim();
        if (!trimmed.equals(value)) {
            // 前后空格一律拒绝而不是自动 trim：静默 trim 会让 "invoice/ 123" 与 "invoice/123"
            // 变成同一个键，于是"写入成功、按原样查却查不到"成了一种可复现的诡异现象。
            throw new IllegalArgumentException(name + " must not have leading/trailing whitespace: '" + brief(value) + "'");
        }
        if (trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(name + " must be a single path segment, actual: " + brief(value));
        }
        if (trimmed.length() > MAX_SEGMENT_LENGTH) {
            throw new IllegalArgumentException(name + " too long: " + brief(value));
        }
        return trimmed;
    }

    private static boolean isAllowed(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
    }

    /** 错误信息里只回显一小段，避免把整个（可能很长的）键打进展厅日志。 */
    private static String brief(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "…";
    }
}
