/*
 * cuishoudingzhi: 催收受控策略服务(运行于 system_server)。
 *
 * 职责:
 *   1) 外呼准入 + 配额校验(checkOutgoingCall)
 *   2) 维护"真号 <-> 展示 token"映射与一次性票据(NumberVault)
 *   3) 真号脱敏(maskNumber),供各泄露出口在交出号码前替换
 *   4) 外呼事件上报 / 配额结算(reportCallEvent)
 *
 * 所有真正的后台(公司催收服务端)决策都委托给 CuishouHoutaiStub,方法名以 cuishouhoutai 前缀标识,
 * 后期整体替换为真实网络实现即可。
 *
 * 编译归属:frameworks/base services.jar。
 * 注册:SystemServer.startOtherServices() 中 startService;SELinux 标签见 service_contexts。
 */
package com.android.server.cuishou;

import android.content.Context;
import android.cuishou.CollectionCallDecision;
import android.cuishou.CollectionSmsDecision;
import android.cuishou.ICollectionPolicyService;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Slog;

import com.android.server.SystemService;

public final class CollectionPolicyService extends SystemService {

    private static final String TAG = "CuishouPolicy";

    /** Binder 服务名,须与 service_contexts、Telecom 侧 client 保持一致。 */
    public static final String SERVICE_NAME = "cuishou_collection_policy";

    // 外呼事件类型。
    public static final int EVENT_CONNECTED = 1;
    public static final int EVENT_DISCONNECTED = 2;

    private final NumberVault mVault = new NumberVault();
    private final CuishouHoutaiStub mHoutai = new CuishouHoutaiStub();

    private final IBinder mBinder = new ICollectionPolicyService.Stub() {

        @Override
        public boolean isManagedDevice() {
            return mHoutai.cuishouhoutaiIsManagedDevice();
        }

        @Override
        public CollectionCallDecision checkOutgoingCall(String rawNumber, Bundle ctx) {
            final CollectionCallDecision d = new CollectionCallDecision();

            // 非受控设备:原样放行,不介入正常拨号。
            // displayToken 必须为 null(不是 rawNumber),否则各出口会把真号误当 token、
            // 触发脱敏分支(如通话记录丢弃 CallerInfo),破坏原生行为。
            if (!mHoutai.cuishouhoutaiIsManagedDevice()) {
                d.allowed = true;
                d.displayToken = null;
                d.remainingQuota = -1;
                return d;
            }

            // 1) 准入:该号码是否属于当前催收员可外呼的借款人。
            final boolean permitted = mHoutai.cuishouhoutaiCheckCallAllowed(rawNumber);
            // 2) 配额:剩余外呼次数(-1 不限)。
            final int remain = mHoutai.cuishouhoutaiRemainingCallQuota();

            if (!permitted || remain == 0) {
                d.allowed = false;
                d.reason = !permitted ? "number_not_in_allowlist" : "quota_exhausted";
                d.remainingQuota = remain;
                return d;
            }

            // 3) 建立 真号<->token 映射,并签发一次性票据。
            d.allowed = true;
            d.displayToken = mVault.putAndMask(rawNumber);
            d.ticket = mVault.issueTicket(rawNumber);
            d.remainingQuota = remain;
            return d;
        }

        @Override
        public String maskNumber(String rawNumber) {
            if (rawNumber == null) {
                return null;
            }
            if (!mHoutai.cuishouhoutaiIsManagedDevice()) {
                return rawNumber;
            }
            return mVault.mask(rawNumber);
        }

        @Override
        public void reportCallEvent(String ticket, int event) {
            if (ticket == null) {
                return;
            }
            mHoutai.cuishouhoutaiReportCallEvent(ticket, event);
            if (event == EVENT_DISCONNECTED) {
                // 结算配额 + 清理该号码映射(F6)。
                mHoutai.cuishouhoutaiConsumeCallQuota(ticket);
                mVault.releaseByTicket(ticket);
            }
        }

        @Override
        public CollectionSmsDecision checkOutgoingSms(String destAddr, String text) {
            final CollectionSmsDecision d = new CollectionSmsDecision();

            // 非受控设备:放行,不介入正常短信。
            if (!mHoutai.cuishouhoutaiIsManagedDevice()) {
                d.allowed = true;
                d.remainingQuota = -1;
                return d;
            }

            // 1) 收件人准入。
            if (!mHoutai.cuishouhoutaiCheckSmsAllowed(destAddr)) {
                d.allowed = false;
                d.reason = "dest_not_in_allowlist";
                return d;
            }
            // 2) 内容合规校验。
            if (!mHoutai.cuishouhoutaiCheckSmsContent(text)) {
                d.allowed = false;
                d.reason = "content_rejected";
                return d;
            }
            // 3) 配额校验。
            final int remain = mHoutai.cuishouhoutaiRemainingSmsQuota();
            if (remain == 0) {
                d.allowed = false;
                d.reason = "quota_exhausted";
                d.remainingQuota = 0;
                return d;
            }
            // 4) 发送即计数:允许的同时扣一条配额(短信无后续结算事件)。
            mHoutai.cuishouhoutaiConsumeSmsQuota();
            d.allowed = true;
            d.remainingQuota = remain < 0 ? -1 : remain - 1;
            return d;
        }

        @Override
        public void reportBlockedIncomingCall(String rawNumber, long timestampMs) {
            // 非受控设备不应产生此上报(调用方已本地判定);防御性再挡一道。
            if (!mHoutai.cuishouhoutaiIsManagedDevice()) {
                return;
            }
            // TODO(cuishouhoutai): 后续同时通知特权应用观察者(CollectionAgent),由其上传后台。
            mHoutai.cuishouhoutaiReportBlockedIncomingCall(rawNumber, timestampMs);
        }

        @Override
        public void reportInboundSms(String fromNumber, String body, long timestampMs, int subId) {
            if (!mHoutai.cuishouhoutaiIsManagedDevice()) {
                return;
            }
            // TODO(cuishouhoutai): 后续同时通知特权应用观察者(CollectionAgent),由其加密上传后台。
            mHoutai.cuishouhoutaiReportInboundSms(fromNumber, body, timestampMs, subId);
        }
    };

    public CollectionPolicyService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        publishBinderService(SERVICE_NAME, mBinder);
        Slog.i(TAG, "CollectionPolicyService published as " + SERVICE_NAME);
    }
}
