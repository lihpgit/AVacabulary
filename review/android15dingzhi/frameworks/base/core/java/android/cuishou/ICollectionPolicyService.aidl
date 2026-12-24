/*
 * cuishoudingzhi: 催收受控设备——外呼/短信准入策略服务接口。
 *
 * 该接口由 system_server 内的 CollectionPolicyService 实现,供 Telecom / Telephony 等
 * 系统组件跨进程调用。核心目标:在受控设备上对借款人号码做隐藏/脱敏,并做外呼准入与配额控制,
 * 防止催收人员直接拿到借款人真实联系方式。
 *
 * 编译归属:frameworks/base framework.jar(android.* 包,所有系统组件可见)。
 */
package android.cuishou;

import android.cuishou.CollectionCallDecision;
import android.cuishou.CollectionSmsDecision;
import android.os.Bundle;

interface ICollectionPolicyService {

    /**
     * 当前设备是否为催收受控设备。
     * 返回 false 时,所有 hook 应原样放行,保证普通设备行为不受影响。
     */
    boolean isManagedDevice();

    /**
     * 外呼准入 + 配额校验。
     *
     * @param rawNumber 待拨打的真实号码(仅在系统内部流转,不下发给界面)。
     * @param ctx       预留上下文(发起方、卡槽等),当前可为空 Bundle。
     * @return 决策结果:是否允许、展示用 token、一次性票据、拒绝原因、剩余配额。
     */
    CollectionCallDecision checkOutgoingCall(String rawNumber, in Bundle ctx);

    /**
     * 真号 -> 展示 token。供各"泄露出口"(来电/去电界面、通话记录、蓝牙 HFP 等)
     * 在把号码交给出口前做脱敏替换。
     * 仅对走过外呼准入(已建立映射)的号码返回 token;未登记号码(紧急号码、来电、
     * 本机联系人等)原样返回,避免误伤。
     */
    String maskNumber(String rawNumber);

    /**
     * 上报外呼事件(接通/挂断等),用于后台配额结算与合规审计。
     * oneway:不阻塞呼叫链路。
     */
    oneway void reportCallEvent(String ticket, int event);

    /**
     * 短信发送准入:校验收件人是否允许、内容是否合规、短信配额是否充足。
     * 允许时后台同时扣减一次短信配额(发送即计数,无后续结算事件)。
     *
     * @param destAddr 收件人号码(借款人真号,仅系统内部流转)。
     * @param text     短信正文(用于内容合规校验)。
     * @return 决策:是否允许、拒绝原因、剩余配额。
     */
    CollectionSmsDecision checkOutgoingSms(String destAddr, String text);

    /**
     * 上报被拒来电(受控催收机不接电话,来电一律拒接)。
     * 供后台记录"借款人回拨"事件,由客服以其它方式统一联系。
     * oneway:不阻塞来电过滤链路;拒接本身由调用方本地决策,此上报失败不影响拒接。
     *
     * @param rawNumber   来电号码(借款人真号,仅系统内部流转;号码不下发给催收员界面)。
     * @param timestampMs 事件时间(毫秒)。
     */
    oneway void reportBlockedIncomingCall(String rawNumber, long timestampMs);

    /**
     * 上报拦截到的来信(受控催收机不收短信,来信一律拦截)。
     * 不入库、不广播,改为把发件号 + 正文转后台,由客服后台统一查看/回复。
     * oneway:不阻塞收信链路;拦截本身由调用方本地决策,此上报失败则该信丢弃、不回退投递。
     *
     * @param fromNumber  发件号码(借款人真号,仅系统内部流转)。
     * @param body        短信正文(含敏感信息,后台须加密传输/存储)。
     * @param timestampMs 收信时间(毫秒)。
     * @param subId       接收卡槽的订阅 ID。
     */
    oneway void reportInboundSms(String fromNumber, String body, long timestampMs, int subId);
}
