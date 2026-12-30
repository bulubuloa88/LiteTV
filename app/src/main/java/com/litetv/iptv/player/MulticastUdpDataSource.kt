package com.litetv.iptv.player

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException

/**
 * High-performance UDP & Multicast DataSource tuned for 8.5Mbps+ IPTV MPEG-TS streams
 * (e.g., udp://@225.1.3.1:30120). Handles the leading '@' in multicast URIs,
 * uses a 2MB OS receive buffer to avoid TS packet drops, and acquires WifiManager.MulticastLock.
 */
@OptIn(UnstableApi::class)
class MulticastUdpDataSource(
    private val appContext: Context,
    private val maxPacketSize: Int = 65535,
    private val socketTimeoutMillis: Int = 10_000
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = MulticastUdpDataSource(context.applicationContext)
    }

    private var uri: Uri? = null
    private var socket: DatagramSocket? = null
    private var multicastSocket: MulticastSocket? = null
    private var address: InetAddress? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var opened = false

    private val packetBuffer = ByteArray(maxPacketSize)
    private val packet = DatagramPacket(packetBuffer, 0, maxPacketSize)
    private var packetRemaining = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val rawUri = dataSpec.uri.toString()
        val hostPort = rawUri
            .removePrefix("udp://")
            .removePrefix("UDP://")
            .removePrefix("rtp://")
            .removePrefix("RTP://")
            .removePrefix("@")
            .substringBefore("/")

        val host = hostPort.substringBefore(":")
        val port = hostPort.substringAfter(":", "1234").toIntOrNull() ?: 1234

        transferInitializing(dataSpec)
        try {
            val inetAddr = InetAddress.getByName(host)
            address = inetAddr

            if (inetAddr.isMulticastAddress) {
                acquireMulticastLock()
                val mSocket = MulticastSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 2 * 1024 * 1024
                    soTimeout = socketTimeoutMillis
                    bind(InetSocketAddress(port))
                    joinGroup(inetAddr)
                }
                multicastSocket = mSocket
                socket = mSocket
            } else {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 2 * 1024 * 1024
                    soTimeout = socketTimeoutMillis
                    bind(InetSocketAddress(port))
                }
            }
        } catch (e: Exception) {
            close()
            throw IOException("UDP open failed for $host:$port", e)
        }

        opened = true
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        if (packetRemaining == 0) {
            try {
                socket?.receive(packet) ?: return C.RESULT_END_OF_INPUT
            } catch (e: SocketTimeoutException) {
                throw IOException("UDP stream timeout", e)
            } catch (e: IOException) {
                throw IOException("UDP read error", e)
            }
            packetRemaining = packet.length
            bytesTransferred(packetRemaining)
        }

        val packetOffset = packet.length - packetRemaining
        val bytesToRead = minOf(packetRemaining, length)
        System.arraycopy(packetBuffer, packetOffset, buffer, offset, bytesToRead)
        packetRemaining -= bytesToRead
        return bytesToRead
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        multicastSocket?.let { mSocket ->
            address?.let { addr ->
                runCatching { mSocket.leaveGroup(addr) }
            }
            multicastSocket = null
        }
        socket?.let {
            runCatching { it.close() }
            socket = null
        }
        address = null
        packetRemaining = 0
        releaseMulticastLock()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("LiteTV_MulticastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
        }
    }
}
