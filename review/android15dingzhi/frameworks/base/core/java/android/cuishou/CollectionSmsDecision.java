/*
 * cuishoudingzhi: 短信发送准入决策结果(跨进程传递的 Parcelable)。
 * 编译归属:frameworks/base framework.jar。
 */
package android.cuishou;

import android.os.Parcel;
import android.os.Parcelable;

public final class CollectionSmsDecision implements Parcelable {

    /** 是否允许本次发送。 */
    public boolean allowed;

    /** 拒绝原因(allowed=false 时有效),如 dest_not_in_allowlist / content_rejected / quota_exhausted。 */
    public String reason;

    /** 剩余短信配额;-1 表示后台未限制。 */
    public int remainingQuota;

    public CollectionSmsDecision() {
    }

    protected CollectionSmsDecision(Parcel in) {
        allowed = in.readBoolean();
        reason = in.readString();
        remainingQuota = in.readInt();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeBoolean(allowed);
        dest.writeString(reason);
        dest.writeInt(remainingQuota);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<CollectionSmsDecision> CREATOR =
            new Creator<CollectionSmsDecision>() {
                @Override
                public CollectionSmsDecision createFromParcel(Parcel in) {
                    return new CollectionSmsDecision(in);
                }

                @Override
                public CollectionSmsDecision[] newArray(int size) {
                    return new CollectionSmsDecision[size];
                }
            };
}
