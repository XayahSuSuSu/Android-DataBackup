package com.xayah.databackup.parcelables

import android.os.Parcel
import android.os.Parcelable

class RusticGuardedSourceParcelable(
    val mSourcePath: String,
    val mPackageName: String,
    val mUserId: Int,
    val mIsApk: Boolean = false,
    val mIsExcluded: Boolean = false,
) : Parcelable {
    private constructor(parcel: Parcel) : this(
        mSourcePath = parcel.readString().orEmpty(),
        mPackageName = parcel.readString().orEmpty(),
        mUserId = parcel.readInt(),
        mIsApk = parcel.readInt() != 0,
        mIsExcluded = parcel.readInt() != 0,
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(mSourcePath)
        parcel.writeString(mPackageName)
        parcel.writeInt(mUserId)
        parcel.writeInt(if (mIsApk) 1 else 0)
        parcel.writeInt(if (mIsExcluded) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<RusticGuardedSourceParcelable> {
        override fun createFromParcel(parcel: Parcel): RusticGuardedSourceParcelable = RusticGuardedSourceParcelable(parcel)
        override fun newArray(size: Int): Array<RusticGuardedSourceParcelable?> = arrayOfNulls(size)
    }
}
