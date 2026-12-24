/*
 * cuishoudingzhi: 后台(公司催收业务服务端)调用占位实现。
 *
 * 真实环境下,下列方法通过 HTTPS / 长连接访问公司催收后台;此处仅给出接口与"安全默认值",
 * 方法名统一用 cuishouhoutai 前缀,后期整体替换为真实网络实现即可。
 *
 * 安全默认值取向:宁可"可用但不隐藏"还是"隐藏但不可用",属于策略取舍 —— 见各方法 TODO。
 * 当前默认把设备视为受控、放行外呼、不限配额,便于先跑通链路;真实实现必须以后台下发为准。
 */
package com.android.server.cuishou;

import android.os.SystemProperties;
import android.util.Slog;

final class CuishouHoutaiStub {

    private static final String TAG = "CuishouHoutai";

    /**
     * 受控标记系统属性(单一真相源)。默认 false:非催收设备不纳管,行为与原生一致(修复 F7)。
     * 催收镜像/开机配置置 true;client 侧也读同一属性做 fail-closed 判断(F4)。
     * 该属性需在 property_contexts 声明,才能由配置方(Device Owner/init)写入。
     */
    static final String PROP_MANAGED = "persist.sys.cuishou.managed";

    /** 设备是否受控。 */
    boolean cuishouhoutaiIsManagedDevice() {
        // TODO(cuishouhoutai): 可替换为 Device Owner 下发的受控标记;当前以系统属性为准。
        return SystemProperties.getBoolean(PROP_MANAGED, false);
    }

    /** 该号码是否属于当前催收员今日可外呼的借款人(白名单)。 */
    boolean cuishouhoutaiCheckCallAllowed(String rawNumber) {
        // TODO(cuishouhoutai): 调用后台白名单校验;注意请求侧也应避免明文外泄真号。
        Slog.i(TAG, "cuishouhoutaiCheckCallAllowed");
        return true;
    }

    /** 剩余外呼配额;-1 表示后台未限制。 */
    int cuishouhoutaiRemainingCallQuota() {
        // TODO(cuishouhoutai): 返回剩余外呼次数。
        return -1;
    }

    /** 通话结束后扣减/结算配额。 */
    void cuishouhoutaiConsumeCallQuota(String ticket) {
        // TODO(cuishouhoutai): 按票据扣减配额。
    }

    /** 上报外呼事件(接通/挂断/时长)供合规审计。 */
    void cuishouhoutaiReportCallEvent(String ticket, int event) {
        // TODO(cuishouhoutai): 上报事件。
        Slog.i(TAG, "cuishouhoutaiReportCallEvent event=" + event);
    }

    // ---- 短信相关 ----

    /** 收件人是否属于当前催收员今日可发短信的借款人(白名单)。 */
    boolean cuishouhoutaiCheckSmsAllowed(String destAddr) {
        // TODO(cuishouhoutai): 向后台校验收件人白名单。
        Slog.i(TAG, "cuishouhoutaiCheckSmsAllowed");
        return true;
    }

    /** 短信内容是否合规(敏感词/模板校验)。 */
    boolean cuishouhoutaiCheckSmsContent(String text) {
        // TODO(cuishouhoutai): 向后台做内容合规校验(敏感词、话术模板等)。
        return true;
    }

    /** 剩余短信配额;-1 表示后台未限制。 */
    int cuishouhoutaiRemainingSmsQuota() {
        // TODO(cuishouhoutai): 返回剩余短信条数。
        return -1;
    }

    /** 发送成功时扣减一条短信配额。 */
    void cuishouhoutaiConsumeSmsQuota() {
        // TODO(cuishouhoutai): 扣减短信配额。
    }

    // ---- inbound(来电拒接 / 来信拦截)上报 ----

    /** 上报被拒来电(受控机不接电话):号码 + 时间,供后台记录借款人回拨。 */
    void cuishouhoutaiReportBlockedIncomingCall(String rawNumber, long timestampMs) {
        // TODO(cuishouhoutai): 上报被拒来电;号码须按后台约定脱敏/加密传输,勿明文落日志。
        Slog.i(TAG, "cuishouhoutaiReportBlockedIncomingCall");
    }

    /** 上报拦截到的来信(受控机不收短信):发件号 + 正文 + 时间 + 卡槽,转后台统一处理。 */
    void cuishouhoutaiReportInboundSms(String fromNumber, String body, long timestampMs, int subId) {
        // TODO(cuishouhoutai): 上报来信(含正文,须加密传输/存储);勿把号码、正文明文落日志。
        Slog.i(TAG, "cuishouhoutaiReportInboundSms subId=" + subId);
    }
}
