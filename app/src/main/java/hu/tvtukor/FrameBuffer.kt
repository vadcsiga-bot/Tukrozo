package hu.tvtukor

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Az utolsó JPEG képkockát tárolja, és megvárja az újat. */
class FrameBuffer {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private var data: ByteArray? = null
    private var seq = 0L

    fun put(bytes: ByteArray) {
        lock.withLock {
            data = bytes
            seq++
            cond.signalAll()
        }
    }

    fun latest(): ByteArray? = lock.withLock { data }

    /** Ha nincs újabb kocka a megadott sorszámnál, legfeljebb timeoutMs-ig vár. */
    fun await(lastSeq: Long, timeoutMs: Long): Pair<ByteArray?, Long> {
        return lock.withLock {
            if (seq == lastSeq) {
                cond.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            Pair(data, seq)
        }
    }
}
