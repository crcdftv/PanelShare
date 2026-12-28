package com.panelshare

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Fila limitada de quadros que nunca bloqueia o produtor.
 *
 * Quando a fila está cheia, descarta os quadros mais antigos que são seguros
 * perder (deltas e keyframes), preservando os quadros de configuração e de
 * resolução sempre que possível. Assim o atraso fica limitado ao tamanho da
 * fila e a rede lenta degrada com queda de quadros em vez de travar o
 * encoder (que, bloqueado, acabaria por derrubar a conexão).
 */
class FrameQueue(private val capacity: Int) {

    private val queue: BlockingQueue<StreamProtocol.Frame> = ArrayBlockingQueue(capacity)

    val size: Int
        get() = queue.size

    val remainingCapacity: Int
        get() = queue.remainingCapacity()

    fun clear() {
        queue.clear()
    }

    fun poll(timeoutMs: Long): StreamProtocol.Frame? {
        return queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun offer(frame: StreamProtocol.Frame): Boolean {
        if (queue.offer(frame)) return true
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val oldest = iterator.next()
            if (isCritical(oldest.type)) continue
            iterator.remove()
            if (queue.offer(frame)) return true
        }
        if (isCritical(frame.type)) {
            queue.clear()
            return queue.offer(frame)
        }
        return false
    }

    private fun isCritical(type: Int): Boolean {
        return type == StreamProtocol.TYPE_CODEC_CONFIG ||
            type == StreamProtocol.TYPE_RESOLUTION
    }
}
