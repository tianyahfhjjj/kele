package com.tian.kele

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * kele main screen: connection status, connect/disconnect, routing mode,
 * subscription import, node list with TCP latency test.
 * The UI is built in code with framework views only (no AndroidX), keeping
 * the APK small and the dependency surface minimal.
 */
class MainActivity : Activity() {

    private lateinit var store: NodeStore
    private var nodes: List<Node> = emptyList()
    private var latencies: Map<String, Long> = emptyMap()

    private lateinit var statusText: TextView
    private lateinit var connectButton: Button
    private lateinit var modeSwitch: Switch
    private lateinit var nodeListView: ListView
    private lateinit var emptyText: TextView
    private lateinit var speedButton: Button

    private val stateListener: () -> Unit = { refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = NodeStore(this)
        nodes = store.loadNodes()
        setContentView(buildLayout())
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        VpnState.addListener(stateListener)
        nodes = store.loadNodes()
        refreshAll()
    }

    override fun onPause() {
        VpnState.removeListener(stateListener)
        super.onPause()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F7F6"))
            setPadding(dp(16), dp(20), dp(16), dp(16))
        }

        val title = TextView(this).apply {
            text = "kele"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0B3D33"))
        }
        root.addView(title)

        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#33524B"))
            setPadding(0, dp(6), 0, dp(14))
        }
        root.addView(statusText)

        connectButton = Button(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            background = roundedBackground("#0E7C66")
            setPadding(0, dp(14), 0, dp(14))
            setOnClickListener { onConnectClicked() }
        }
        root.addView(
            connectButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(4))
        }
        modeRow.addView(TextView(this).apply {
            text = "国内直连分流"
            textSize = 16f
            setTextColor(Color.parseColor("#0B3D33"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        modeSwitch = Switch(this).apply {
            isChecked = store.splitMode
            setOnCheckedChangeListener { _, checked ->
                if (store.splitMode != checked) {
                    store.splitMode = checked
                    toast(if (checked) "已切换为分流模式" else "已切换为全局模式")
                    if (VpnState.status == VpnState.Status.RUNNING) {
                        KeleVpnService.restart(this@MainActivity)
                    }
                    refreshStatus()
                }
            }
        }
        modeRow.addView(modeSwitch)
        root.addView(modeRow)
        root.addView(TextView(this).apply {
            text = "开：国内域名和 IP 直连，其余走代理。关：全部走代理（全局）。"
            textSize = 12f
            setTextColor(Color.parseColor("#6B7F7A"))
            setPadding(0, 0, 0, dp(10))
        })

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actionRow.addView(actionButton("导入订阅") { showImportDialog() }, weightedParams())
        speedButton = actionButton("测速选最快") { runSpeedTest() }
        actionRow.addView(speedButton, weightedParams())
        actionRow.addView(actionButton("清空节点") { confirmClearNodes() }, weightedParams())
        root.addView(actionRow)

        root.addView(TextView(this).apply {
            text = "节点（点选切换，长按删除；延迟为 TCP 连接延迟）"
            textSize = 13f
            setTextColor(Color.parseColor("#6B7F7A"))
            setPadding(0, dp(14), 0, dp(6))
        })

        emptyText = TextView(this).apply {
            text = "还没有节点。点「导入订阅」，把订阅内容粘贴进来。"
            textSize = 15f
            setTextColor(Color.parseColor("#33524B"))
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, dp(32))
        }
        root.addView(emptyText)

        nodeListView = ListView(this).apply {
            divider = null
            setOnItemClickListener { _, _, position, _ -> selectNode(nodes[position]) }
            setOnItemLongClickListener { _, _, position, _ ->
                confirmDeleteNode(nodes[position])
                true
            }
        }
        root.addView(
            nodeListView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return root
    }

    private fun weightedParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }

    private fun actionButton(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(Color.parseColor("#0B3D33"))
        background = roundedBackground("#DCEBE6")
        setOnClickListener { onClick() }
    }

    private fun roundedBackground(color: String): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(12).toFloat()
    }

    private fun refreshAll() {
        refreshStatus()
        refreshNodeList()
    }

    private fun refreshStatus() {
        val selected = nodes.firstOrNull { it.id == store.selectedNodeId }
        statusText.text = when (VpnState.status) {
            VpnState.Status.RUNNING -> "● ${VpnState.message}"
            VpnState.Status.STARTING -> "◌ ${VpnState.message.ifBlank { "正在连接…" }}"
            VpnState.Status.STOPPING -> "◌ 正在断开…"
            VpnState.Status.ERROR -> "✕ ${VpnState.message}"
            VpnState.Status.STOPPED -> when {
                nodes.isEmpty() -> "未连接 · 还没有节点"
                selected != null -> "未连接 · 当前节点：${selected.displayName}"
                else -> "未连接 · 共 ${nodes.size} 个节点"
            }
        }
        connectButton.text = when (VpnState.status) {
            VpnState.Status.RUNNING, VpnState.Status.STARTING -> "断开"
            VpnState.Status.STOPPING -> "正在断开…"
            else -> "连接"
        }
        connectButton.isEnabled = VpnState.status != VpnState.Status.STOPPING
        if (::modeSwitch.isInitialized && modeSwitch.isChecked != store.splitMode) {
            modeSwitch.isChecked = store.splitMode
        }
    }

    private fun refreshNodeList() {
        emptyText.visibility = if (nodes.isEmpty()) View.VISIBLE else View.GONE
        nodeListView.visibility = if (nodes.isEmpty()) View.GONE else View.VISIBLE
        nodeListView.adapter = NodeAdapter()
    }

    private inner class NodeAdapter : BaseAdapter() {
        override fun getCount(): Int = nodes.size
        override fun getItem(position: Int): Node = nodes[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val node = nodes[position]
            val selected = node.id == store.selectedNodeId
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBackground(if (selected) "#CDE8DF" else "#FFFFFF")
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this@MainActivity).apply {
                text = (if (selected) "✓ " else "") + node.displayName
                textSize = 16f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(Color.parseColor("#0B3D33"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(this@MainActivity).apply {
                text = "${node.protocol} · ${node.server}:${node.port}" +
                    if (node.network != "tcp") " · ${node.network}" else ""
                textSize = 12f
                setTextColor(Color.parseColor("#6B7F7A"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts)
            val latency = latencies[node.id]
            row.addView(TextView(this@MainActivity).apply {
                text = when {
                    latency == null -> ""
                    latency < 0 -> "超时"
                    else -> "${latency} ms"
                }
                textSize = 14f
                setTextColor(
                    Color.parseColor(
                        when {
                            latency == null -> "#6B7F7A"
                            latency < 0 -> "#B3261E"
                            latency < 200 -> "#0E7C66"
                            else -> "#B26A00"
                        }
                    )
                )
            })
            return row
        }
    }

    // -------------------------------------------------------------- actions

    private fun onConnectClicked() {
        when (VpnState.status) {
            VpnState.Status.RUNNING, VpnState.Status.STARTING -> KeleVpnService.stop(this)
            VpnState.Status.STOPPING -> Unit
            else -> {
                if (nodes.isEmpty()) {
                    toast("还没有节点，先导入订阅")
                    showImportDialog()
                    return
                }
                if (store.selectedNodeId == null) {
                    store.selectedNodeId = nodes.first().id
                }
                requestNotificationPermission()
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent != null) {
                    startActivityForResult(prepareIntent, REQUEST_VPN_PERMISSION)
                } else {
                    KeleVpnService.start(this)
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                KeleVpnService.start(this)
            } else {
                toast("VPN 权限被拒绝，kele 没法建立隧道")
                VpnState.update(VpnState.Status.ERROR, "VPN 权限被拒绝")
            }
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private fun selectNode(node: Node) {
        if (store.selectedNodeId == node.id) return
        store.selectedNodeId = node.id
        refreshAll()
        if (VpnState.status == VpnState.Status.RUNNING) {
            toast("切换到 ${node.displayName}，正在重连…")
            KeleVpnService.restart(this)
        }
    }

    private fun confirmDeleteNode(node: Node) {
        AlertDialog.Builder(this)
            .setTitle("删除节点")
            .setMessage("删除「${node.displayName}」？")
            .setPositiveButton("删除") { _, _ ->
                nodes = nodes.filter { it.id != node.id }
                store.saveNodes(nodes)
                if (store.selectedNodeId == node.id) {
                    store.selectedNodeId = nodes.firstOrNull()?.id
                }
                refreshAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearNodes() {
        if (nodes.isEmpty()) {
            toast("本来就没有节点")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空节点")
            .setMessage("删掉全部 ${nodes.size} 个节点？订阅内容不会保留，需要重新导入。")
            .setPositiveButton("清空") { _, _ ->
                if (VpnState.status == VpnState.Status.RUNNING) KeleVpnService.stop(this)
                nodes = emptyList()
                latencies = emptyMap()
                store.saveNodes(nodes)
                store.selectedNodeId = null
                refreshAll()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "把订阅内容粘贴到这里（base64 订阅或节点链接，一行一个）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            gravity = Gravity.TOP
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!clipText.isNullOrBlank() &&
            (clipText.contains("://") || clipText.length > 40)
        ) {
            input.setText(clipText)
            input.setSelection(clipText.length)
        }
        AlertDialog.Builder(this)
            .setTitle("导入订阅")
            .setView(input)
            .setPositiveButton("替换现有") { _, _ -> importSubscription(input.text.toString(), replace = true) }
            .setNeutralButton("追加") { _, _ -> importSubscription(input.text.toString(), replace = false) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importSubscription(text: String, replace: Boolean) {
        val result = SubscriptionParser.parse(text)
        if (result.nodes.isEmpty()) {
            val detail = result.errors.take(5).joinToString("\n")
            AlertDialog.Builder(this)
                .setTitle("导入失败")
                .setMessage(detail.ifBlank { "没有解析到任何节点" })
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        nodes = if (replace) {
            result.nodes
        } else {
            (nodes + result.nodes).distinctBy { it.id }
        }
        store.saveNodes(nodes)
        if (nodes.none { it.id == store.selectedNodeId }) {
            store.selectedNodeId = nodes.first().id
        }
        refreshAll()
        val message = buildString {
            append("导入成功，共 ${nodes.size} 个节点")
            if (result.errors.isNotEmpty()) {
                append("\n有 ${result.errors.size} 行没解析成功：\n")
                append(result.errors.take(5).joinToString("\n"))
            }
        }
        AlertDialog.Builder(this)
            .setTitle("导入完成")
            .setMessage(message)
            .setPositiveButton("好", null)
            .show()
    }

    private fun runSpeedTest() {
        if (nodes.isEmpty()) {
            toast("还没有节点，先导入订阅")
            return
        }
        speedButton.isEnabled = false
        speedButton.text = "测速中…"
        val snapshot = nodes
        thread(name = "kele-speedtest") {
            val results = SpeedTest.measureAll(snapshot)
            runOnUiThread {
                latencies = results
                val sorted = snapshot.sortedWith(
                    compareBy<Node> { node ->
                        val latency = results[node.id] ?: -1L
                        if (latency < 0) Long.MAX_VALUE else latency
                    }
                )
                nodes = sorted
                store.saveNodes(nodes)
                val fastest = sorted.firstOrNull { (results[it.id] ?: -1L) >= 0 }
                if (fastest != null) {
                    val changed = store.selectedNodeId != fastest.id
                    store.selectedNodeId = fastest.id
                    toast("最快：${fastest.displayName}（${results[fastest.id]} ms）")
                    if (changed && VpnState.status == VpnState.Status.RUNNING) {
                        KeleVpnService.restart(this)
                    }
                } else {
                    toast("全部节点 TCP 连接超时，检查网络或订阅是否过期")
                }
                speedButton.isEnabled = true
                speedButton.text = "测速选最快"
                refreshAll()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQUEST_VPN_PERMISSION = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
    }
}
