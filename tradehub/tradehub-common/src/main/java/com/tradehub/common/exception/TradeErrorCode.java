package com.tradehub.common.exception;

/**
 * 交易域错误码。
 *
 * <p>分段约定见 {@link ErrorCode}。每个域自己维护一个枚举，避免所有人改同一个文件。
 *
 * <p>⚠️ 编号不是自由的：{@code R} 出网时只保留<b>数字位</b>（段位字母被丢掉，见
 * {@link ErrorCode} 的说明），所以新码必须避开的不是"字符串重复"，而是"数字部分重复"。
 * 本枚举里 A 段的 000x 号已经撞上了 B 段：{@code A0001/B0001}、{@code A0101/B0101}、
 * {@code A0201/B0201}、{@code A0301/B0301} 在响应体里是同一个整数。
 * 新的"请求本身有问题"一族因此从 {@code A0011} 起编号，刻意避开 A0001..A0003 这三个
 * 已经被 B 段占掉的数字位。
 */
public enum TradeErrorCode implements ErrorCode {

    // ---------- A 段：用户端错误，可直接提示用户 ----------
    PARAM_INVALID("A0001", "参数校验失败"),
    /**
     * 请求体压根不是合法 JSON（多一个引号、少一个逗号）。
     *
     * <p>必须有独立错误码，不能并进 {@link #PARAM_INVALID}：两者的修法完全不同 ——
     * 参数非法是"值写错了"，报文不可解析是"报文根本没成形"。混成一个码，
     * 排障会从错误的方向开始。
     */
    REQUEST_UNREADABLE("A0011", "请求报文不可解析"),
    /** 方法用错（对只支持 POST 的资源发了 GET）。要映射到 405，不是 400。 */
    METHOD_NOT_ALLOWED("A0012", "该资源不支持该请求方法"),
    /** 路径打错。要映射到 404 —— 网关按 4xx / 5xx 做的统计意义完全不同。 */
    RESOURCE_NOT_FOUND("A0013", "请求的资源不存在"),
    /** 缺必填的请求参数或请求头。 */
    MISSING_REQUEST_PARAM("A0014", "缺少必填的请求参数或请求头"),
    /** Content-Type 不受支持（把 JSON 端点当表单提交）。 */
    MEDIA_TYPE_UNSUPPORTED("A0015", "不支持该请求内容类型"),
    ORDER_NOT_FOUND("A0101", "订单不存在"),
    ORDER_STATUS_ILLEGAL("A0102", "订单当前状态不允许该操作"),
    ORDER_STATE_CONFLICT("A0103", "订单状态已被其他请求变更，请刷新后重试"),
    IDEMPOTENT_KEY_MISSING("A0104", "缺少幂等标记，拒绝处理"),
    STOCK_NOT_ENOUGH("A0201", "库存不足"),
    STOCK_RELEASE_EXCEED("A0202", "释放库存超过已预扣数量"),
    CART_EMPTY("A0301", "购物车为空，无法分摊优惠"),
    COUPON_NOT_APPLICABLE("A0302", "优惠券不适用当前订单"),
    /**
     * 商品不存在（读路径）。
     *
     * <p>编号从 {@code A0501} 起，语义另起一段（A05xx = 商品目录）。理由是这里的"不存在"
     * 与 {@link #ORDER_NOT_FOUND} 是两类不同的事：订单不存在通常是参数错或数据被清理，
     * 而商品不存在在<b>空值缓存</b>（防穿透）语境下是一个会被高频返回、且会被缓存起来的结论。
     * 共用一个码会让"缓存里有 300 条空值"这件事在监控上完全看不出来。
     */
    PRODUCT_NOT_FOUND("A0501", "商品不存在"),
    /**
     * 文件不存在（发票 / 售后凭证等对象尚未生成或已被清理）。
     *
     * <p>编号另起 A06xx 段（对象存储）。它与 {@link #RESOURCE_NOT_FOUND} 的区别是：
     * 后者指"路由打错了"，前者指"路由是对的、这个对象确实还没有" ——
     * 而后者是调用方的错，前者在"发票还没开"的语境下是正常业务状态。
     */
    DOCUMENT_NOT_FOUND("A0601", "文件不存在或尚未生成"),
    /** 上传内容不合法（空内容 / 超出上限 / 类型不允许）。 */
    DOCUMENT_INVALID("A0602", "上传的文件不合法"),
    AUTH_REQUIRED("A0401", "未登录或登录已过期"),
    AUTH_FORBIDDEN("A0402", "无权访问该资源"),

    // ---------- B 段：系统错误，提示用户"稍后重试" ----------
    DEPENDENCY_TIMEOUT("B0001", "依赖服务响应超时"),
    SYSTEM_BUSY("B0002", "系统繁忙，请稍后重试"),
    RATE_LIMITED("B0003", "请求过于频繁，请稍后重试"),
    SEQUENCE_EXHAUSTED("B0101", "订单号序列耗尽，请重试"),
    MQ_SEND_FAILED("B0201", "消息发送失败"),
    DB_CONFLICT("B0301", "数据写入冲突"),

    // ---------- C 段：第三方错误 ----------
    PAY_CHANNEL_ERROR("C0101", "支付渠道异常"),
    PAY_CALLBACK_INVALID("C0102", "支付回调验签失败");

    private final String code;
    private final String message;

    TradeErrorCode(String code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public String getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }
}
