package dev.weixiao.wxfilemanager.utils

import dev.weixiao.wxfilemanager.model.SmbServer

/**
 * 已保存 SMB 服务器列表的纯数据操作，便于单元测试。
 * 地址和用户名在 SMB 中不区分大小写，用它们判断是否为同一台服务器。
 */
object SavedServers {

    sealed interface UpdateResult {
        data class Updated(val servers: List<SmbServer>) : UpdateResult
        data object NotFound : UpdateResult
        data object Duplicate : UpdateResult
        data object InvalidHost : UpdateResult
    }

    fun sameEndpoint(a: SmbServer, b: SmbServer): Boolean =
        a.host.equals(b.host, ignoreCase = true) &&
            a.user.equals(b.user, ignoreCase = true)

    /** 新增或替换相同地址、用户名的服务器。 */
    fun upsert(servers: List<SmbServer>, server: SmbServer): List<SmbServer> {
        val index = servers.indexOfFirst { sameEndpoint(it, server) }
        if (index < 0) return servers + server
        return servers.toMutableList().also { it[index] = server }
    }

    /** 编辑指定条目；返回新列表，或说明原条目已消失/目标与另一条重复。 */
    fun replace(
        servers: List<SmbServer>,
        original: SmbServer,
        updated: SmbServer
    ): UpdateResult {
        if (updated.host.isBlank()) return UpdateResult.InvalidHost
        val index = servers.indexOfFirst { sameEndpoint(it, original) }
        if (index < 0) return UpdateResult.NotFound
        if (servers.withIndex().any { (i, server) ->
                i != index && sameEndpoint(server, updated)
            }
        ) {
            return UpdateResult.Duplicate
        }
        return UpdateResult.Updated(
            servers.toMutableList().also { it[index] = updated }
        )
    }

    fun remove(servers: List<SmbServer>, target: SmbServer): List<SmbServer> =
        servers.filterNot { sameEndpoint(it, target) }
}
