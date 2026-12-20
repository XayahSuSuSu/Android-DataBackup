package com.xayah.databackup.parcelables

import android.os.Parcel
import android.os.Parcelable

class BytesParcelable(val bytes: ByteArray) : Parcelable {
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeByteArray(bytes)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<BytesParcelable> {
        override fun createFromParcel(parcel: Parcel): BytesParcelable = BytesParcelable(checkNotNull(parcel.createByteArray()))
        override fun newArray(size: Int): Array<BytesParcelable?> = arrayOfNulls(size)
    }
}
