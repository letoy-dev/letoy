package com.letoy.agent.android.runtime.adb

import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 无线调试的开关与端口发现。重启后 adbd 不再监听 5555，非 root 只能
 * 经无线调试切回：App 持 WRITE_SECURE_SETTINGS（一次性 pm grant）→ 开无线调试 →
 * NSD（mDNS）找 _adb-tls-connect._tcp 的随机端口 → 经它 adb tcpip 5555 → 关回。
 * NSD 放 App 侧：rootfs 里的 adb mdns 发现不了服务（要系统 mDNS 栈）。
 */
object WirelessDebug {
    const val WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"
    private const val ADB_WIFI = "adb_wifi_enabled"
    private const val CONNECT = "_adb-tls-connect._tcp"
    private const val PAIRING = "_adb-tls-pairing._tcp"

    fun hasGrant(context: Context): Boolean =
        context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun enabled(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, ADB_WIFI, 0) == 1

    /** 一体真机教训（探针 4）：App 身份（持权限）写入有效；返回是否写成功 */
    fun setEnabled(context: Context, on: Boolean): Boolean =
        runCatching { Settings.Global.putInt(context.contentResolver, ADB_WIFI, if (on) 1 else 0) }.getOrDefault(false)

    /**
     * 阻塞发现本机无线调试端口，超时返回 null。同一 WiFi 里别的手机也会广播，
     * 只认解析到本机地址的服务。解析一次只能挂一个（系统限制），发现事件排队处理。
     */
    fun findPort(context: Context, timeoutMs: Long): Int? = findPort(context, timeoutMs, CONNECT)

    /** 无线调试「配对」服务端口（Android 11+ 的配对码流程） */
    fun findPairingPort(context: Context, timeoutMs: Long): Int? = findPort(context, timeoutMs, PAIRING)

    private fun findPort(context: Context, timeoutMs: Long, serviceType: String): Int? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val pending = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val startFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        // 申请 MulticastLock：省电或后台模式下多款机型默认过滤 mDNS 组播包
        val mlock = runCatching {
            val wm = context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            wm?.createMulticastLock("letoy-adb-nsd")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { pending.offer(info) }
            override fun onStartDiscoveryFailed(t: String, e: Int) { startFailed.set(true) }
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        val started = runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }.isSuccess
        if (!started) {
            runCatching { if (mlock?.isHeld == true) mlock.release() }
            return null
        }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && !startFailed.get()) {
                // 500ms 窗口里收发现的单子，逐个解析（一次只能挂一个 resolver）
                val first = pending.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                val hit = resolve(context, nsd, first)
                if (hit != null && hit.second) return hit.first
                while (System.currentTimeMillis() < deadline && !startFailed.get()) {
                    val more = pending.poll() ?: break
                    val h = resolve(context, nsd, more)
                    if (h != null && h.second) return h.first
                }
            }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
            runCatching { if (mlock?.isHeld == true) mlock.release() }
        }
        return null
    }

    /** 解析单个服务 → (端口, 是否本机地址)。34+ 用 ServiceInfoCallback，更旧用 resolveService */
    private fun resolve(context: Context, nsd: NsdManager, info: NsdServiceInfo): Pair<Int, Boolean>? =
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                var cb: NsdManager.ServiceInfoCallback? = null
                try {
                    val holder = arrayOfNulls<Pair<Int, Boolean>>(1)
                    val latch = java.util.concurrent.CountDownLatch(1)
                    cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceUpdated(si: NsdServiceInfo) {
                            if (si.hostAddresses.isNotEmpty() && holder[0] == null) {
                                holder[0] = si.port to si.hostAddresses.any(::isLocal)
                                latch.countDown()
                            }
                        }
                        override fun onServiceInfoCallbackRegistrationFailed(e: Int) { latch.countDown() }
                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                    nsd.registerServiceInfoCallback(info, context.mainExecutor, cb)
                    latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    holder[0]
                } finally {
                    cb?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
                }
            } else {
                resolveLegacy(nsd, info)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun resolveLegacy(nsd: NsdManager, info: NsdServiceInfo): Pair<Int, Boolean>? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val holder = arrayOfNulls<Pair<Int, Boolean>>(1)
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(si: NsdServiceInfo) {
                holder[0] = si.port to listOfNotNull(si.host).any(::isLocal)
                latch.countDown()
            }
            override fun onResolveFailed(si: NsdServiceInfo, e: Int) { latch.countDown() }
        })
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return holder[0]
    }

    private fun isLocal(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress) return true
        val local = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
        }.getOrDefault(emptyList())
        return local.any { it.address.contentEquals(addr.address) }
    }
}
