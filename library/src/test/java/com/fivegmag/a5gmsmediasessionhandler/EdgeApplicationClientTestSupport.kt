package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Parcelable
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor

/**
 * What the tests of the EDGE-5 API need of the platform: the bundles of the unit tests keep nothing, so the request is a Bundle that answers the
 * keys it was given, and the reply is read from the values that the Media Session Handler puts into the Bundles that it builds.
 */
class BundleRecorder {
    /** The last value put under each key, of any Bundle built since [start] or the last [clear] */
    val values = LinkedHashMap<String, Any?>()

    fun start() {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } answers { values[firstArg()] = secondArg<String?>(); Unit }
        every { anyConstructed<Bundle>().putBoolean(any(), any()) } answers { values[firstArg()] = secondArg<Boolean>(); Unit }
        every { anyConstructed<Bundle>().putInt(any(), any()) } answers { values[firstArg()] = secondArg<Int>(); Unit }
        every { anyConstructed<Bundle>().putLong(any(), any()) } answers { values[firstArg()] = secondArg<Long>(); Unit }
        every { anyConstructed<Bundle>().putParcelable(any(), any()) } answers { values[firstArg()] = secondArg<Parcelable?>(); Unit }
        every { anyConstructed<Bundle>().putStringArrayList(any(), any()) } answers { values[firstArg()] = secondArg<ArrayList<String>?>(); Unit }
        every { anyConstructed<Bundle>().putParcelableArrayList(any(), any()) } answers { values[firstArg()] = secondArg<ArrayList<out Parcelable>?>(); Unit }
    }

    fun clear() = values.clear()

    fun stop() = unmockkConstructor(Bundle::class)
}

/** A request Bundle that gives the values of the keys that the test names and nothing for any other key */
fun requestBundle(vararg entries: Pair<String, Any?>): Bundle {
    val bundle = mockk<Bundle>(relaxed = true)
    every { bundle.getString(any()) } returns null
    every { bundle.getBoolean(any()) } returns false
    every { bundle.getParcelable<Parcelable>(any()) } returns null
    every { bundle.getStringArrayList(any()) } returns null
    every { bundle.getParcelableArrayList<Parcelable>(any()) } returns null
    every { bundle.containsKey(any()) } returns false
    for ((key, value) in entries) {
        every { bundle.containsKey(key) } returns true
        @Suppress("UNCHECKED_CAST")
        when {
            value is String -> every { bundle.getString(key) } returns value
            value is Boolean -> every { bundle.getBoolean(key) } returns value
            value is Long -> every { bundle.getLong(key) } returns value
            value is Parcelable -> every { bundle.getParcelable<Parcelable>(key) } returns value
            value is List<*> && value.all { it is String } -> every { bundle.getStringArrayList(key) } returns ArrayList(value as List<String>)
            value is List<*> -> every { bundle.getParcelableArrayList<Parcelable>(key) } returns ArrayList(value as List<Parcelable>)
            else -> throw IllegalArgumentException("not handled: $key")
        }
    }
    return bundle
}

/** A message of the Messenger of the Media Session Handler, sent by the application whose replies go to [replyTo] */
fun edgeMessage(what: Int, replyTo: Messenger?, vararg entries: Pair<String, Any?>): Message {
    val msg = mockk<Message>(relaxed = true)
    val bundle = requestBundle(*entries)
    every { msg.data } returns bundle
    every { msg.peekData() } returns bundle
    msg.replyTo = replyTo
    msg.what = what
    return msg
}
