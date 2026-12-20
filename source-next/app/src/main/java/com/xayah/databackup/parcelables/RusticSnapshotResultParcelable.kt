package com.xayah.databackup.parcelables

import android.os.Parcel
import android.os.Parcelable

class RusticSnapshotResultParcelable(
    val mSnapshotId: String,
    val mDirtyPaths: List<String>,
    val mIsGuardLost: Boolean,
    val mFailedPaths: List<String> = emptyList(),
) : Parcelable {
    private constructor(parcel: Parcel) : this(
        mSnapshotId = parcel.readString().orEmpty(),
        mDirtyPaths = parcel.createStringArrayList().orEmpty(),
        mIsGuardLost = parcel.readInt() != 0,
        mFailedPaths = parcel.createStringArrayList().orEmpty(),
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(mSnapshotId)
        parcel.writeStringList(mDirtyPaths)
        parcel.writeInt(if (mIsGuardLost) 1 else 0)
        parcel.writeStringList(mFailedPaths)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<RusticSnapshotResultParcelable> {
        override fun createFromParcel(parcel: Parcel): RusticSnapshotResultParcelable = RusticSnapshotResultParcelable(parcel)
        override fun newArray(size: Int): Array<RusticSnapshotResultParcelable?> = arrayOfNulls(size)
    }
}
