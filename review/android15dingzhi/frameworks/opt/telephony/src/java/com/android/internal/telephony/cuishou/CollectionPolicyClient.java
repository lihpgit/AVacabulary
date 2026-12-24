/*
 * cuishoudingzhi: Telephony(com.android.phone / radio 域)侧访问 system_server 中
 * CollectionPolicyService 的轻封装,用于短信发送准入。
 *
 * 与 Telecom 侧的同名封装相互独立(分属不同编译模块),共用同一个 system_server 服务与 AIDL。
 * 服务名须与 CollectionPolicyService.SERVICE_NAME 及 service_contexts 中一致。
 */
package com.android.internal.telephony.cuishou;

import android.cuishou.CollectionSmsDecision;
import android.cuishou.ICollectionPolicyService;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.telephony.Rlog;

public final class CollectionPolicyClient {

    private static final String TAG = "CuishouSms";
    private static final String SERVICE_NAME = "cuishou_collection_policy";
    // 受控标记属性,与 CuishouHoutaiStub.PROP_MANAGED 保持一致(跨模块,只能重复字面量)。
    private static final String PROP_MANAGED = "persist.sys.cuishou.managed";

    private CollectionPolicyClient() {
    }

    private static ICollectionPolicyService get() {
        final IBinder b = ServiceManager.getService(SERVICE_NAME);
        return b == null ? null : ICollectionPolicyService.Stub.asInterface(b);
    }

    private static boolean isManagedDevice() {
        return SystemProperties.getBoolean(PROP_MANAGED, false);
    }

    /**
     * 短信发送准入(收件人白名单 + 内容合规 + 配额)。
     *
     * 策略服务不可用时的取舍(修复 F4):
     *  - 受控设备 → fail-closed:返回"拒绝"决策,宁可发不出也不放过;
     *  - 非受控设备 → fail-open:返回 null,调用方按原生放行。
     * 注意:受控设备服务不可用时紧急短信也会被拦,属已知边界(见 open-issues)。
     */
    public static CollectionSmsDecision checkOutgoingSms(String destAddr, String text) {
        final ICollectionPolicyService s = get();
        if (s == null) {
            return onServiceUnavailable("service_unavailable");
        }
        try {
            return s.checkOutgoingSms(destAddr, text);
        } catch (RemoteException e) {
            Rlog.w(TAG, "checkOutgoingSms failed: " + e);
            return onServiceUnavailable("service_error");
        }
    }

    private static CollectionSmsDecision onServiceUnavailable(String reason) {
        if (!isManagedDevice()) {
            return null; // 非受控:fail-open
        }
        final CollectionSmsDecision d = new CollectionSmsDecision();
        d.allowed = false;
        d.reason = "policy_unavailable:" + reason;
        return d;
    }

    // ---- 来信拦截(受控机不收短信) ----

    /**
     * 受控催收机是否应拦截此来信(不入库、不广播,改为上报后台)。
     * 决策仅依赖本地受控标记,不走策略服务 —— 拦截不依赖服务在线,
     * 服务挂了也绝不把借款人来信漏给催收员的短信 App。
     */
    public static boolean shouldInterceptInboundSms() {
        return isManagedDevice();
    }

    /** 上报拦截到的来信(尽力而为,失败则该信丢弃、不回退投递)。 */
    public static void reportInboundSms(String fromNumber, String body, long timestampMs, int subId) {
        final ICollectionPolicyService s = get();
        if (s == null) {
            return;
        }
        try {
            s.reportInboundSms(fromNumber, body, timestampMs, subId);
        } catch (RemoteException ignored) {
            // 上报失败不影响拦截(该信已被丢弃)。
        }
    }
}
