/*
 * cuishoudingzhi: 真号 <-> 展示 token 映射 + 一次性票据存储(进程内,仅 system_server 可见)。
 *
 * 设计要点:
 *   - 真号只在 system_server 内部保存,绝不随 token 一起下发给界面/记录。
 *   - token 对同一真号稳定(同次会话多出口展示一致),但不可被外部逆推。
 *   - ticket 为一次性,随通话结束消费,用于事件上报与配额结算。
 *
 * 注:当前为内存实现(演示/评审用)。真实落地可考虑受控生命周期清理、加密存储等,见 TODO。
 */
package com.android.server.cuishou;

import android.telephony.PhoneNumberUtils;
import android.util.ArrayMap;

import java.security.SecureRandom;
import java.util.Map;

final class NumberVault {

    private final Object mLock = new Object();
    private final Map<String, String> mRealToToken = new ArrayMap<>();
    private final Map<String, String> mTokenToReal = new ArrayMap<>();
    private final Map<String, String> mTicketToReal = new ArrayMap<>();
    private final SecureRandom mRnd = new SecureRandom();

    /** 存入真号并返回稳定 token;已存在则复用。映射 key 用归一化号码,出口查得到。 */
    String putAndMask(String real) {
        if (real == null) {
            return null;
        }
        final String key = normalize(real);
        synchronized (mLock) {
            String token = mRealToToken.get(key);
            if (token == null) {
                token = "CS-" + hex(10);
                mRealToToken.put(key, token);
                mTokenToReal.put(token, real);
            }
            return token;
        }
    }

    /**
     * 真号 -> token。
     * cuishoudingzhi: 仅对走过外呼准入(已建立映射)的号码脱敏;未命中时原样返回,
     * 避免误伤紧急号码、来电、本机联系人等未登记号码(修复 F1)。
     * 查询 key 与 put 同样归一化,防止因分隔符/区号差异查不到映射(修复 F3)。
     */
    String mask(String real) {
        if (real == null) {
            return null;
        }
        final String key = normalize(real);
        synchronized (mLock) {
            final String token = mRealToToken.get(key);
            return token != null ? token : real;
        }
    }

    /** token -> 真号;无则 null。供需要真号拨号/回填的受控出口使用。 */
    String resolve(String token) {
        synchronized (mLock) {
            return mTokenToReal.get(token);
        }
    }

    /** 为一次外呼签发一次性票据。 */
    String issueTicket(String real) {
        synchronized (mLock) {
            final String ticket = "CSTK-" + hex(16);
            mTicketToReal.put(ticket, real);
            return ticket;
        }
    }

    /**
     * 通话结束:作废票据,并清理该号码的 真号<->token 映射(F6,防内存只增不减)。
     * F2 之后各出口的 token 由 Call 对象缓存,不再依赖此 vault,故此处清理对出口无影响;
     * 代价仅是同一号码的下一通外呼会重新分配 token(无需跨通话稳定)。
     */
    void releaseByTicket(String ticket) {
        if (ticket == null) {
            return;
        }
        synchronized (mLock) {
            final String real = mTicketToReal.remove(ticket);
            if (real != null) {
                final String token = mRealToToken.remove(normalize(real));
                if (token != null) {
                    mTokenToReal.remove(token);
                }
            }
        }
    }

    /** 号码归一化,保证 put/lookup 用同一 key(去分隔符等);失败则回退原值。 */
    private static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        final String n = PhoneNumberUtils.normalizeNumber(raw);
        return (n != null && !n.isEmpty()) ? n : raw;
    }

    private String hex(int bytes) {
        final byte[] b = new byte[bytes];
        mRnd.nextBytes(b);
        final StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }
}
