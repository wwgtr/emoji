package com.wwgtr.emoji

import android.os.Parcel
import android.os.Parcelable

/**
 * Result of a single shell command executed through the Shizuku user service.
 * Streams are truncated inside the service so we never blow the Binder 1MB limit.
 */
data class CommandResult(
    val command: String,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val durationMs: Long,
    val truncated: Boolean
) : Parcelable {

    constructor(parcel: Parcel) : this(
        parcel.readString() ?: "",
        parcel.readInt(),
        parcel.readString() ?: "",
        parcel.readString() ?: "",
        parcel.readLong(),
        parcel.readByte().toInt() != 0
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(command)
        parcel.writeInt(exitCode)
        parcel.writeString(stdout)
        parcel.writeString(stderr)
        parcel.writeLong(durationMs)
        parcel.writeByte(if (truncated) 1 else 0)
    }

    override fun describeContents(): Int = 0

    val ok: Boolean get() = exitCode == 0

    companion object CREATOR : Parcelable.Creator<CommandResult> {
        override fun createFromParcel(parcel: Parcel): CommandResult = CommandResult(parcel)
        override fun newArray(size: Int): Array<CommandResult?> = arrayOfNulls(size)
    }
}
