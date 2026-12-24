/*
 * cuishoudingzhi: Telecom 侧访问 system_server 中 CollectionPolicyService 的轻封装。
 *
 * Telecom(com.android.server.telecom)以 android.uid.system 运行、SELinux 域为 system_app,
 * 通过 ServiceManager 按名取回 Binder,再用 AIDL 接口调用。
 *
 * 服务名须与 CollectionPolicyService.SERVICE_NAME 及 service_contexts 中一致。
 */
package com.android.server.telecom.cuishou;

import android.cuishou.CollectionCallDecision;
import android.cuishou.ICollectionPolicyService;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.util.Log;

public final class CollectionPolicyClient {

    private static final String TAG = "Telecom.Cuishou";
    private static final String SERVICE_NAME = "cuishou_collection_policy";
    // 受控标记属性,与 CuishouHoutaiStub.PROP_MANAGED 保持一致(跨模块,只能重复字面量)。
    private static final String PROP_MANAGED = "persist.sys.cuishou.managed";

    public static final int EVENT_CONNECTED = 1;
    public static final int EVENT_DISCONNECTED = 2;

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
     * 外呼准入 + 配额校验,并取回脱敏 token 与票据。
     *
     * 策略服务不可用时的取舍(修复 F4):
     *  - 受控设备 → fail-closed:返回"拒绝"决策,宁可打不出也不放过(紧急呼叫在上游已豁免,不受影响);
     *  - 非受控设备 → fail-open:返回 null,调用方按原生放行。
     */
    public static CollectionCallDecision checkOutgoingCall(String rawNumber) {
        final ICollectionPolicyService s = get();
        if (s == null) {
            return onServiceUnavailable("service_unavailable");
        }
        try {
            return s.checkOutgoingCall(rawNumber, new Bundle());
        } catch (RemoteException e) {
            Log.w(TAG, "checkOutgoingCall failed", e);
            return onServiceUnavailable("service_error");
        }
    }

    private static CollectionCallDecision onServiceUnavailable(String reason) {
        if (!isManagedDevice()) {
            return null; // 非受控:fail-open
        }
        final CollectionCallDecision d = new CollectionCallDecision();
        d.allowed = false;
        d.reason = "policy_unavailable:" + reason;
        return d;
    }

    /** 真号 -> 展示 token;服务不可用时回退为原值(由各出口切片决定是否放行)。 */
    public static String maskNumber(String rawNumber) {
        final ICollectionPolicyService s = get();
        if (s == null) {
            return rawNumber;
        }
        try {
            final String t = s.maskNumber(rawNumber);
            return t != null ? t : rawNumber;
        } catch (RemoteException e) {
            return rawNumber;
        }
    }

    /** 上报外呼事件(接通/挂断)。 */
    public static void reportCallEvent(String ticket, int event) {
        if (ticket == null) {
            return;
        }
        final ICollectionPolicyService s = get();
        if (s == null) {
            return;
        }
        try {
            s.reportCallEvent(ticket, event);
        } catch (RemoteException ignored) {
            // 上报失败不影响通话。
        }
    }

    // ---- 来电拒接(受控机不接电话) ----

    /**
     * 受控催收机是否应拒接此来电。
     * 决策仅依赖本地受控标记,不走策略服务 —— 拒接不依赖服务在线,
     * 彻底避免"服务挂了→漏接→真号在界面/通话记录露脸"。
     * 紧急号码等已在 CallsManager.onSuccessfulIncomingCall 的豁免块中放行,不会走到这里。
     */
    public static boolean shouldRejectIncomingCall() {
        return isManagedDevice();
    }

    /** 上报被拒来电(尽力而为,失败不影响拒接)。 */
    public static void reportBlockedIncomingCall(String rawNumber, long timestampMs) {
        final ICollectionPolicyService s = get();
        if (s == null) {
            return;
        }
        try {
            s.reportBlockedIncomingCall(rawNumber, timestampMs);
        } catch (RemoteException ignored) {
            // 上报失败不影响拒接。
        }
    }
}
