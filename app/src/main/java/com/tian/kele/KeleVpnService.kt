package com.tian.kele

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification as LibboxNotification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * kele's VPN service.
 *
 * The app itself (UI, subscription parsing, node storage, config building,
 * this VpnService glue) is written for kele. The proxy protocol core is the
 * official sing-box libbox library (GPL-3.0), embedded as an AAR built from
 * the pinned upstream source in CI; see README for the licence notice.
 */
class KeleVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null
    private var interfaceListener: InterfaceUpdateListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var underlyingNetwork: Network? = null

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kele-vpn").apply { isDaemon = true }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> worker.execute { stopVpn() }
            ACTION_RESTART -> {
                startForegroundNotification()
                worker.execute {
                    cleanupAfterFailure()
                    startVpn()
                }
            }
            else -> {
                startForegroundNotification()
                worker.execute { startVpn() }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        worker.execute { stopVpn() }
        super.onRevoke()
    }

    override fun onDestroy() {
        worker.execute { stopVpn() }
        super.onDestroy()
    }

    // ------------------------------------------------------------ lifecycle

    private fun startVpn() {
        if (commandServer != null) return
        val store = NodeStore(this)
        val nodes = store.loadNodes()
        val node = nodes.firstOrNull { it.id == store.selectedNodeId } ?: nodes.firstOrNull()
        if (node == null) {
            VpnState.update(VpnState.Status.ERROR, "还没有节点，先导入订阅")
            stopSelf()
            return
        }
        VpnState.update(VpnState.Status.STARTING, "正在连接 ${node.displayName}…", node.displayName)
        try {
            setupLibboxOnce()
            val rulesDir = store.rulesDir().absolutePath
            val cachePath = File(filesDir, "cache.db").absolutePath
            val config = ConfigBuilder.build(node, store.splitMode, rulesDir, cachePath)
            Libbox.checkConfig(config)
            val server = Libbox.newCommandServer(this, this)
            server.start()
            try {
                server.startOrReloadService(config, OverrideOptions())
            } catch (e: Exception) {
                runCatching { server.close() }
                throw e
            }
            commandServer = server
            VpnState.update(
                VpnState.Status.RUNNING,
                "已连接 ${node.displayName}（${if (store.splitMode) "分流" else "全局"}）",
                node.displayName
            )
            updateNotification("已连接 ${node.displayName}")
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            cleanupAfterFailure()
            VpnState.update(VpnState.Status.ERROR, "连接失败：${e.message ?: e.javaClass.simpleName}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopVpn() {
        if (commandServer == null && tunFd == null) {
            VpnState.update(VpnState.Status.STOPPED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        VpnState.update(VpnState.Status.STOPPING, "正在断开…")
        cleanupAfterFailure()
        VpnState.update(VpnState.Status.STOPPED, "已断开")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupAfterFailure() {
        commandServer?.let { server ->
            runCatching { server.closeService() }
            runCatching { server.close() }
        }
        commandServer = null
        runCatching { tunFd?.close() }
        tunFd = null
        unregisterNetworkCallback()
    }

    private fun setupLibboxOnce() {
        synchronized(setupLock) {
            if (libboxReady) return
            val baseDir = File(filesDir, "libbox").apply { mkdirs() }
            val options = SetupOptions()
            options.setBasePath(baseDir.absolutePath)
            options.setWorkingPath(baseDir.absolutePath)
            options.setTempPath(cacheDir.absolutePath)
            options.setFixAndroidStack(true)
            options.setLogMaxLines(3000L)
            options.setDebug(false)
            options.setCrashReportSource("kele")
            options.setAppVersion("1.0.0")
            options.setAppMarketingVersion("1.0.0")
            Libbox.setup(options)
            libboxReady = true
            Log.i(TAG, "libbox version: ${Libbox.version()}")
        }
    }

    // ---------------------------------------------------------- notification

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "kele 连接状态", NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val notification = buildNotification("正在连接…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, KeleVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("kele")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_kele)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_kele),
                    "断开",
                    stopIntent
                ).build()
            )
            .build()
    }

    // ------------------------------------------------- CommandServerHandler

    override fun serviceStop() {
        worker.execute { stopVpn() }
    }

    override fun serviceReload() {
        worker.execute {
            val server = commandServer ?: return@execute
            val store = NodeStore(this)
            val nodes = store.loadNodes()
            val node = nodes.firstOrNull { it.id == store.selectedNodeId } ?: nodes.firstOrNull()
                ?: return@execute
            try {
                val config = ConfigBuilder.build(
                    node, store.splitMode,
                    store.rulesDir().absolutePath,
                    File(filesDir, "cache.db").absolutePath
                )
                server.startOrReloadService(config, OverrideOptions())
            } catch (e: Exception) {
                Log.e(TAG, "reload failed", e)
                VpnState.update(VpnState.Status.ERROR, "重载配置失败：${e.message}")
            }
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus {
        val status = SystemProxyStatus()
        status.setAvailable(false)
        status.setEnabled(false)
        return status
    }

    override fun setSystemProxyEnabled(enabled: Boolean) {
        // Android has no system-wide proxy switch for VPN apps; nothing to do.
    }

    override fun triggerNativeCrash() {
        // Debug hook from the command server; intentionally not implemented.
    }

    override fun writeDebugMessage(message: String) {
        Log.d(TAG, message)
    }

    override fun connectSSHAgent(): Int {
        throw Exception("kele 不支持 SSH agent")
    }

    // ---------------------------------------------------- PlatformInterface

    override fun localDNSTransport(): LocalDNSTransport = KeleLocalDnsTransport()

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) throw Exception("protect(fd) 失败")
    }

    override fun openTun(options: TunOptions): Int {
        val builder = Builder()
            .setSession("kele")
            .setMtu(options.getMTU())
            .setBlocking(false)

        val inet4 = options.getInet4Address()
        while (inet4.hasNext()) {
            val prefix = inet4.next()
            builder.addAddress(prefix.address(), prefix.prefix())
        }
        val inet6 = options.getInet6Address()
        while (inet6.hasNext()) {
            val prefix = inet6.next()
            builder.addAddress(prefix.address(), prefix.prefix())
        }

        runCatching {
            val dnsServers = options.getDNSServerAddress()
            while (dnsServers.hasNext()) {
                builder.addDnsServer(dnsServers.next())
            }
        }

        var addedRoute = false
        val route4 = options.getInet4RouteAddress()
        while (route4.hasNext()) {
            val prefix = route4.next()
            builder.addRoute(prefix.address(), prefix.prefix())
            addedRoute = true
        }
        val route6 = options.getInet6RouteAddress()
        while (route6.hasNext()) {
            val prefix = route6.next()
            builder.addRoute(prefix.address(), prefix.prefix())
            addedRoute = true
        }
        if (!addedRoute) {
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val exclude4 = options.getInet4RouteExcludeAddress()
            while (exclude4.hasNext()) {
                val prefix = exclude4.next()
                builder.excludeRoute(
                    android.net.IpPrefix(InetAddress.getByName(prefix.address()), prefix.prefix())
                )
            }
            val exclude6 = options.getInet6RouteExcludeAddress()
            while (exclude6.hasNext()) {
                val prefix = exclude6.next()
                builder.excludeRoute(
                    android.net.IpPrefix(InetAddress.getByName(prefix.address()), prefix.prefix())
                )
            }
        }

        val includePackages = options.getIncludePackage().toList()
        val excludePackages = options.getExcludePackage().toList()
        if (includePackages.isNotEmpty()) {
            for (pkg in includePackages) {
                runCatching { builder.addAllowedApplication(pkg) }
            }
        } else {
            // Keep kele itself out of the tunnel so the proxy outbound, the
            // bootstrap DNS and the speed test never loop into the VPN.
            runCatching { builder.addDisallowedApplication(packageName) }
            for (pkg in excludePackages) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        underlyingNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }

        val pfd = builder.establish()
            ?: throw Exception("建立 TUN 失败：VPN 权限可能已被撤销")
        tunFd = pfd
        return pfd.fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        val owner = ConnectionOwner()
        owner.setUserId(-1)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return owner
        val uid = try {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            connectivity.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort)
            )
        } catch (e: Exception) {
            -1
        }
        if (uid >= 0) {
            owner.setUserId(uid)
            val packages = runCatching {
                packageManager.getPackagesForUid(uid)?.toList() ?: emptyList()
            }.getOrDefault(emptyList())
            owner.setAndroidPackageNames(ListStringIterator(packages))
        }
        return owner
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        interfaceListener = listener
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                underlyingNetwork = network
                reportDefaultInterface(network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                underlyingNetwork = network
                reportDefaultInterface(network)
            }

            override fun onLost(network: Network) {
                if (underlyingNetwork == network) {
                    underlyingNetwork = null
                    interfaceListener?.updateDefaultInterface("", -1, false, false)
                }
            }
        }
        networkCallback = callback
        connectivity.registerNetworkCallback(request, callback)
        // Report the current underlying network right away if there is one.
        connectivity.activeNetwork?.let { network ->
            val caps = connectivity.getNetworkCapabilities(network)
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                underlyingNetwork = network
                reportDefaultInterface(network)
            }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        unregisterNetworkCallback()
        if (interfaceListener == listener) interfaceListener = null
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        }
    }

    private fun reportDefaultInterface(network: Network) {
        val listener = interfaceListener ?: return
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val linkProperties: LinkProperties = connectivity.getLinkProperties(network) ?: return
        val interfaceName = linkProperties.interfaceName ?: return
        val index = runCatching {
            java.net.NetworkInterface.getByName(interfaceName)?.index ?: -1
        }.getOrDefault(-1)
        val caps = connectivity.getNetworkCapabilities(network)
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        listener.updateDefaultInterface(interfaceName, index, metered, false)
        runCatching { setUnderlyingNetworks(arrayOf(network)) }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val result = ArrayList<NetworkInterface>()
        val javaInterfaces = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        }.getOrDefault(emptyList())
        for (javaInterface in javaInterfaces) {
            if (!runCatching { javaInterface.isUp }.getOrDefault(false)) continue
            val item = NetworkInterface()
            item.setIndex(javaInterface.index)
            item.setName(javaInterface.name)
            item.setMTU(runCatching { javaInterface.mtu }.getOrDefault(1500))
            var flags = IFF_UP or IFF_RUNNING
            if (runCatching { javaInterface.isLoopback }.getOrDefault(false)) flags = flags or IFF_LOOPBACK
            if (runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)) flags = flags or IFF_MULTICAST
            if (runCatching { javaInterface.isPointToPoint }.getOrDefault(false)) flags = flags or IFF_POINTOPOINT
            item.setFlags(flags)
            val addresses = javaInterface.interfaceAddresses.mapNotNull { interfaceAddress ->
                val address = interfaceAddress.address ?: return@mapNotNull null
                val host = address.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                "$host/${interfaceAddress.networkPrefixLength}"
            }
            item.setAddresses(ListStringIterator(addresses))
            item.setType(interfaceTypeOf(javaInterface.name))
            // DNS servers / gateway of the underlying network, when this is it.
            val network = underlyingNetwork
            val linkProperties = network?.let { connectivity.getLinkProperties(it) }
            if (linkProperties != null && linkProperties.interfaceName == javaInterface.name) {
                item.setDNSServer(
                    ListStringIterator(
                        linkProperties.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
                    )
                )
                item.setGateway(
                    ListStringIterator(
                        linkProperties.routes.mapNotNull { route ->
                            route.gateway?.hostAddress?.substringBefore('%')
                        }.filter { it != "0.0.0.0" && it != "::" }
                    )
                )
                val caps = network?.let { connectivity.getNetworkCapabilities(it) }
                item.setMetered(
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                )
            } else {
                item.setDNSServer(ListStringIterator(emptyList()))
                item.setGateway(ListStringIterator(emptyList()))
                item.setMetered(false)
            }
            result.add(item)
        }
        return ListNetworkInterfaceIterator(result)
    }

    private fun interfaceTypeOf(name: String): Int = when {
        name.startsWith("wlan") || name.startsWith("wifi") -> Libbox.InterfaceTypeWIFI
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") ->
            Libbox.InterfaceTypeCellular
        name.startsWith("eth") -> Libbox.InterfaceTypeEthernet
        else -> Libbox.InterfaceTypeOther
    }

    override fun underNetworkExtension(): Boolean = false

    override fun underAppStore(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState {
        // libbox WIFIState has no no-arg constructor; SSID/BSSID are
        // constructor parameters (verified against libbox.aar).
        return WIFIState("", "")
    }

    override fun clearDNSCache() {
        // No app-level DNS cache to clear.
    }

    override fun sendNotification(notification: LibboxNotification) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "kele 连接状态", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val title = notification.getTitle().ifBlank { "kele" }
        val body = listOf(notification.getSubtitle(), notification.getBody())
            .filter { it.isNotBlank() }.joinToString("\n")
        manager.notify(
            notification.getIdentifier().hashCode(),
            builder.setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_stat_kele)
                .setAutoCancel(true)
                .build()
        )
    }

    override fun cancelNotification(identifier: String, typeID: Int) {
        getSystemService(NotificationManager::class.java).cancel(identifier.hashCode())
    }

    override fun startNeighborMonitor(listener: NeighborUpdateListener) {
        // Neighbor discovery is not used by kele.
    }

    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {
    }

    override fun registerMyInterface(name: String) {
        Log.i(TAG, "tun interface: $name")
    }

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {
        throw Exception("kele 不提供 shell")
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession {
        throw Exception("kele 不提供 shell")
    }

    override fun lookupUser(username: String): PlatformUser {
        throw Exception("kele 不支持用户查询")
    }

    override fun lookupSFTPServer(): String {
        throw Exception("kele 不支持 SFTP")
    }

    override fun readSystemSSHHostKey(): String {
        throw Exception("kele 不支持 SSH")
    }

    override fun tailscaleHostname(): String = ""

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: io.nekohasekai.libbox.BridgeOptions): io.nekohasekai.libbox.BridgeSession {
        throw Exception("kele 不支持 bridge")
    }

    // ------------------------------------------------------- local DNS glue

    /**
     * Only used if a config ever asks for a "local" DNS server (kele's own
     * config does not). Resolves through the underlying non-VPN network so
     * queries cannot loop into the tunnel.
     */
    private inner class KeleLocalDnsTransport : LocalDNSTransport {
        override fun raw(): Boolean = false

        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            val cleanDomain = domain.trimEnd('.')
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val type = if (network == "ip6") DnsResolver.TYPE_AAAA else DnsResolver.TYPE_A
                val latch = CountDownLatch(1)
                var result: List<InetAddress> = emptyList()
                var failed = false
                DnsResolver.getInstance().query(
                    underlyingNetwork,
                    cleanDomain,
                    type,
                    { command -> command.run() },
                    null,
                    object : DnsResolver.Callback<MutableList<InetAddress>> {
                        override fun onAnswer(answer: MutableList<InetAddress>, rcode: Int) {
                            result = answer
                            latch.countDown()
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            failed = true
                            latch.countDown()
                        }
                    }
                )
                latch.await(10, TimeUnit.SECONDS)
                if (failed || result.isEmpty()) {
                    ctx.errorCode(2) // SERVFAIL
                } else {
                    ctx.success(
                        result.mapNotNull { it.hostAddress?.substringBefore('%') }
                            .joinToString("\n")
                    )
                }
            } else {
                try {
                    val addresses = InetAddress.getAllByName(cleanDomain)
                        .filter { (network == "ip6") == (it is java.net.Inet6Address) }
                    if (addresses.isEmpty()) ctx.errorCode(3) // NXDOMAIN-ish
                    else ctx.success(
                        addresses.mapNotNull { it.hostAddress?.substringBefore('%') }
                            .joinToString("\n")
                    )
                } catch (e: Exception) {
                    ctx.errorCode(2)
                }
            }
        }

        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            ctx.errorCode(2)
        }
    }

    companion object {
        private const val TAG = "kele"
        private const val CHANNEL_ID = "kele_vpn"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.tian.kele.START"
        const val ACTION_STOP = "com.tian.kele.STOP"
        const val ACTION_RESTART = "com.tian.kele.RESTART"

        // Linux IFF_* flag values expected by libbox.
        private const val IFF_UP = 0x1
        private const val IFF_LOOPBACK = 0x8
        private const val IFF_POINTOPOINT = 0x10
        private const val IFF_RUNNING = 0x40
        private const val IFF_MULTICAST = 0x1000

        private val setupLock = Any()

        @Volatile
        private var libboxReady = false

        fun start(context: Context) {
            val intent = Intent(context, KeleVpnService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restart(context: Context) {
            val intent = Intent(context, KeleVpnService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KeleVpnService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}

/** Adapts a Kotlin list to libbox's StringIterator. */
class ListStringIterator(private val items: List<String>) : StringIterator {
    private var index = 0
    override fun len(): Int = items.size
    override fun hasNext(): Boolean = index < items.size
    override fun next(): String = items[index++]
}

class ListNetworkInterfaceIterator(
    private val items: List<NetworkInterface>
) : NetworkInterfaceIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun next(): NetworkInterface = items[index++]
}

fun StringIterator.toList(): List<String> {
    val result = ArrayList<String>()
    while (hasNext()) result.add(next())
    return result
}
