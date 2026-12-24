/*
 * cuishoudingzhi: 外呼准入决策结果(跨进程传递的 Parcelable)。
 * 编译归属:frameworks/base framework.jar。
 */
package android.cuishou;

import android.os.Parcel;
import android.os.Parcelable;

public final class CollectionCallDecision implements Parcelable {

    /** 是否允许本次外呼。 */
    public boolean allowed;

    /** 展示用脱敏号(token)。禁止把真号交给界面/记录时用它替换。 */
    public String displayToken;

    /** 本次外呼的一次性票据,用于后续事件上报与配额结算;拒绝时为 null。 */
    public String ticket;

    /** 拒绝原因(allowed=false 时有效),如 number_not_in_allowlist / quota_exhausted。 */
    public String reason;

    /** 剩余外呼配额;-1 表示后台未限制。 */
    public int remainingQuota;

    public CollectionCallDecision() {
    }

    protected CollectionCallDecision(Parcel in) {
        allowed = in.readBoolean();
        displayToken = in.readString();
        ticket = in.readString();
        reason = in.readString();
        remainingQuota = in.readInt();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeBoolean(allowed);
        dest.writeString(displayToken);
        dest.writeString(ticket);
        dest.writeString(reason);
        dest.writeInt(remainingQuota);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<CollectionCallDecision> CREATOR =
            new Creator<CollectionCallDecision>() {
                @Override
                public CollectionCallDecision createFromParcel(Parcel in) {
                    return new CollectionCallDecision(in);
                }

                @Override
                public CollectionCallDecision[] newArray(int size) {
                    return new CollectionCallDecision[size];
                }
            };
}
