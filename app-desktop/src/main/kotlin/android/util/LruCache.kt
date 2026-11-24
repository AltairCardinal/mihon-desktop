package android.util

/** Android extension ABI backed by the AndroidX cache already used by the desktop runtime. */
open class LruCache<K : Any, V : Any>(maxSize: Int) : androidx.collection.LruCache<K, V>(maxSize)
