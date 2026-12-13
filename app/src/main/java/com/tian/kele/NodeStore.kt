package com.tian.kele

import android.content.Context
import java.io.File

/**
 * Persists imported nodes in the app's private storage (filesDir) and the
 * small bits of UI state (selected node, routing mode) in SharedPreferences.
 * Nothing is hard-coded; nodes only ever come from what the user pastes in.
 */
class NodeStore(context: Context) {

    private val appContext = context.applicationContext
    private val nodesFile = File(appContext.filesDir, "nodes.json")
    private val prefs = appContext.getSharedPreferences("kele", Context.MODE_PRIVATE)

    fun loadNodes(): List<Node> {
        if (!nodesFile.exists()) return emptyList()
        return try {
            val parsed = Json.parse(nodesFile.readText(Charsets.UTF_8))
            (parsed as? List<*>)?.mapNotNull { item ->
                (item as? Map<*, *>)?.let { map ->
                    @Suppress("UNCHECKED_CAST")
                    Node.fromJsonMap(map as Map<String, Any?>)
                }
            }?.filter { it.server.isNotBlank() && it.port in 1..65535 } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveNodes(nodes: List<Node>) {
        val text = Json.stringify(nodes.map { it.toJsonMap() })
        val tmp = File(appContext.filesDir, "nodes.json.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(nodesFile)) {
            nodesFile.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    var selectedNodeId: String?
        get() = prefs.getString(KEY_SELECTED, null)
        set(value) {
            prefs.edit().putString(KEY_SELECTED, value).apply()
        }

    /** true = 国内直连分流， false = 全局代理 */
    var splitMode: Boolean
        get() = prefs.getBoolean(KEY_SPLIT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SPLIT, value).apply()
        }

    /** Directory the bundled cn rule-sets are copied to for libbox to read. */
    fun rulesDir(): File {
        val dir = File(appContext.filesDir, "rules")
        if (!dir.exists()) dir.mkdirs()
        for (name in listOf("geoip-cn.srs", "geosite-cn.srs")) {
            val target = File(dir, name)
            val assetBytes = appContext.assets.open("rules/$name").use { it.readBytes() }
            if (!target.exists() || target.length() != assetBytes.size.toLong()) {
                target.writeBytes(assetBytes)
            }
        }
        return dir
    }

    companion object {
        private const val KEY_SELECTED = "selected_node_id"
        private const val KEY_SPLIT = "split_mode"
    }
}
