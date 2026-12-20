package com.phonepctransfer.net

import android.net.Uri
import com.phonepctransfer.data.Dir
import com.phonepctransfer.data.Kind
import com.phonepctransfer.data.MsgItem
import com.phonepctransfer.data.Status
import com.phonepctransfer.util.FileIO
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 清单拉取式文件夹传输（dp 能力，Android 端；PC 端 LinkDir.java 的镜像）。
 *
 * 发送端：扫描目录生成清单（相对路径 / 大小 / 每个文件 SHA-256）→ 发 dir_manifest →
 *        等接收端逐个 dir_pull → 用现有成员发送管线供应该成员；接收端全部校验完成后回 dir_done。
 * 接收端：收 dir_manifest 建任务（持久化）→ 逐个 dir_pull 拉取 → 落盘后算 SHA-256 校验 →
 *        记完成标记并回 dir_file_ack / dir_progress → 全部完成发 dir_done。
 * 取消：任一方取消 → 任务状态 cancelled 落盘（墓碑）；在线立即 dir_state 通知对方自动取消并回确认，
 *      离线则对方重连续拉/续供时拿到 cancelled 标记自动取消并发取消通知。
 * 源文件被删：发送端在拉取前/发送中核对源文件存在与大小，发现被删/变动自动取消整个任务并通知接收端。
 */
internal class LinkDir(private val L: Link) {

    companion object {
        const val ROLE_SEND = "send"
        const val ROLE_RECV = "recv"
        const val ACTIVE = "active"
        const val CANCELLED = "cancelled"
        const val DONE = "done"
        const val FAILED = "failed"

        /** 单个成员校验失败/超时的最大尝试次数 */
        const val MAX_MEMBER_ATTEMPTS = 3

        /** 接收端等一个成员收完的最短时限；超按文件大小放宽（每 MB 4s） */
        const val MEMBER_WAIT_MIN_MS = 60_000L

        private const val BUFSZ = 1 shl 20

        private fun hexOf(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) sb.append(String.format("%02x", x))
            return sb.toString()
        }

        fun md5Hex(s: String): String = try {
            val md = MessageDigest.getInstance("MD5")
            hexOf(md.digest(s.toByteArray(StandardCharsets.UTF_8)))
        } catch (e: Exception) {
            java.util.UUID.randomUUID().toString().replace("-", "")
        }

        /** 成员的确定性 mid：dirMid + 相对路径 → 32 位十六进制。断线重连后同一成员仍是同一 mid，半成品可按 mid 续传 */
        fun memberMid(dirMid: String, rel: String): String = md5Hex("$dirMid|$rel")

        fun dirStrList(j: JSONObject?, key: String): List<String> {
            val out = ArrayList<String>()
            val a = j?.optJSONArray(key) ?: return out
            for (i in 0 until a.length()) {
                if (!a.isNull(i)) out.add(a.optString(i))
            }
            return out
        }

        fun dirLongList(j: JSONObject?, key: String): List<Long> {
            val out = ArrayList<Long>()
            val a = j?.optJSONArray(key) ?: return out
            for (i in 0 until a.length()) {
                out.add(if (a.isNull(i)) -1L else a.optLong(i, -1L))
            }
            return out
        }

        fun parseItems(task: JSONObject?): List<JSONObject> {
            val out = ArrayList<JSONObject>()
            val a = task?.optJSONArray("items") ?: return out
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { out.add(it) }
            return out
        }

        fun buildTask(
            mid: String, role: String, peer: String, name: String, path: String,
            rels: List<String>, sizes: List<Long>, shas: List<String>, skipped: Int, totalSize: Long
        ): JSONObject {
            val items = JSONArray()
            for (i in rels.indices) {
                items.put(
                    JSONObject()
                        .put("p", rels[i])
                        .put("s", sizes.getOrElse(i) { -1L })
                        .put("h", shas.getOrElse(i) { "" })
                )
            }
            val now = System.currentTimeMillis()
            return JSONObject()
                .put("mid", mid)
                .put("role", role)
                .put("peer", peer)
                .put("name", name)
                .put("path", path)
                .put("state", ACTIVE)
                .put("reason", "")
                .put("cancelledAcked", false)
                .put("skipped", skipped)
                .put("fileCount", rels.size)
                .put("totalSize", totalSize)
                .put("items", items)
                .put("done", JSONArray())
                .put("bytesDone", 0L)
                .put("pct", 0)
                .put("createdAt", now)
                .put("updatedAt", now)
        }

        fun isUriLike(s: String): Boolean =
            s.startsWith("content://") || s.startsWith("file://") || s.startsWith("/")
    }

    /** 发送端：正在供应中的目录任务（serve 循环跑在发送串行队列线程上） */
    private val serves = ConcurrentHashMap<String, ServeState>()
    /** 接收端：正在拉取的目录任务（pull 循环跑在独立 daemon 线程上） */
    private val pulls = ConcurrentHashMap<String, PullState>()
    /** 发送端还没进入 serve 循环时先到的 dir_pull 请求：mid → 待处理相对路径队列 */
    private val pendingPulls = ConcurrentHashMap<String, LinkedBlockingQueue<String>>()

    // ==================== 工具 ====================

    /** 对 content:// 或文件路径计算 SHA-256（失败抛异常） */
    private fun sha256Of(uriOrPath: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val ins: InputStream
        val raw = Uri.parse(uriOrPath)
        if (raw.scheme == "content" || raw.scheme == "file") {
            ins = FileIO.openSource(L.ctx, raw) ?: throw java.io.IOException("打不开源: $uriOrPath")
        } else {
            ins = File(uriOrPath).inputStream()
        }
        ins.use { input ->
            val buf = ByteArray(BUFSZ)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return hexOf(md.digest())
    }

    /** 该 mid 是否是某个 dp 目录任务正在拉取的成员（接收端 file_done 走新流程的判据） */
    fun isManagedDir(dirMid: String): Boolean = pulls.containsKey(dirMid)

    /** 某成员 mid 是否属于某个 dp 目录任务：是则返回 (dirMid, relPath)，否则 null */
    fun memberOfMid(memberMid: String): Pair<String, String>? {
        val st = L.store ?: return null
        if (memberMid.isEmpty()) return null
        for (t in st.loadDirTasks()) {
            val mid = t.optString("mid")
            for (it in parseItems(t)) {
                val p = it.optString("p")
                if (memberMid == memberMid(mid, p)) return Pair(mid, p)
            }
        }
        return null
    }

    /** 源文件一致性核对：存在、可打开、大小等于清单声明（拿不到大小则只看能否打开） */
    private fun sourceOk(f: FileIO.TreeFile?, wantSize: Long): Boolean {
        if (f == null) return false
        if (wantSize >= 0L) {
            val sz = FileIO.querySize(L.ctx, f.uri)
            if (sz >= 0L && sz != wantSize) return false
        }
        val ins = FileIO.openSource(L.ctx, f.uri) ?: return false
        runCatching { ins.close() }
        return true
    }

    // ==================== 发送端 ====================

    private class ServeState(val mid: String, val item: MsgItem, val treeUri: Uri) {
        val pulls = LinkedBlockingQueue<String>()
        @Volatile var state: String = ACTIVE
        @Volatile var reason: String = ""
        val fileByRel = HashMap<String, FileIO.TreeFile>()
    }

    private fun sendBubble(mid: String, item: MsgItem?, task: JSONObject?): MsgItem {
        val peer = item?.peerIp ?: task?.optString("peer", "").orEmpty()
        val name = item?.fileName ?: task?.optString("name", "folder") ?: "folder"
        val size = item?.fileSize ?: task?.optLong("totalSize", 0L) ?: 0L
        val path = item?.filePath ?: task?.optString("path", "").orEmpty()
        val count = item?.dirCount ?: task?.optInt("fileCount", 0) ?: 0
        return MsgItem(
            mid = mid, dir = Dir.SELF, kind = Kind.FILE, fileName = name,
            fileSize = size, filePath = path, progress = task?.optInt("pct", 0) ?: 0,
            isDir = true, dirCount = count, peerIp = peer
        )
    }

    /**
     * 发送端新流程（dp）：生成/复用校验清单 → 发 dir_manifest → 等 dir_pull 逐个供应成员。
     * 跑在发送串行队列线程上（占用单任务槽直到结束/断线/取消）。
     */
    fun serveSendFolder(treeUri: Uri, item: MsgItem, files: List<FileIO.TreeFile>, skipped: Int) {
        val mid = item.mid
        val store = L.store
        if (L.isCanceled(mid)) {
            L.log("文件夹 ${item.fileName} 已被取消，跳过后到的发送任务")
            store?.removePending(mid)
            return
        }
        val s = L.sessionForPending(item.peerIp)
        if (s == null) {
            L.setFileVote(Link.VOTE_NO_NETWORK, true, item.peerIp)
            store?.addPending(item)
            return
        }
        if (L.cancelled.contains(mid)) {
            L.cancelled.remove(mid)
            return
        }
        // 任务已取消（墓碑）：告知对端并收尾
        var task = store?.getDirTask(mid)
        if (task != null && CANCELLED == task.optString("state") && ROLE_SEND == task.optString("role")) {
            L.log("文件夹任务 ${item.fileName} 已是取消状态，不再发送")
            L.sendOrDrop(s, Protocol.dirState(mid, CANCELLED, task.optString("reason", "已取消"), false), "dir_state", quiet = true)
            store?.removePending(mid)
            return
        }
        // 复用持久化清单（断线续传免重算 SHA-256）；否则现算
        val rels = ArrayList<String>()
        val sizes = ArrayList<Long>()
        val shas = ArrayList<String>()
        var totalSize = 0L
        if (task != null && ROLE_SEND == task.optString("role") && treeUri.toString() == task.optString("path")) {
            val its = parseItems(task)
            for (it in its) {
                val p = it.optString("p", "")
                val sz = it.optLong("s", -1L)
                rels.add(p); sizes.add(sz); shas.add(it.optString("h", ""))
                if (sz > 0L) totalSize += sz
            }
        }
        val reused = rels.isNotEmpty()
        if (!reused) {
            rels.clear(); sizes.clear(); shas.clear(); totalSize = 0L
            L.log("开始生成文件夹校验清单 ${item.fileName}（${files.size} 个文件）")
            for (f in files) {
                val rel = f.relPath
                var sz = f.size
                val q = runCatching { FileIO.querySize(L.ctx, f.uri) }.getOrDefault(-1L)
                if (q >= 0L) sz = q
                val sha: String
                try {
                    sha = sha256Of(f.uri.toString())
                } catch (t: Throwable) {
                    autoCancelSendTask(mid, task, "源文件读取失败（可能已被删除）: $rel", s, item)
                    return
                }
                rels.add(rel); sizes.add(sz); shas.add(sha)
                totalSize += sz.coerceAtLeast(0L)
            }
            task = buildTask(mid, ROLE_SEND, item.peerIp, item.fileName, treeUri.toString(),
                rels, sizes, shas, skipped, totalSize)
            store?.saveDirTask(task)
        } else {
            // 沿用旧清单：断线期间源文件被删/被改 → 自动取消任务
            val byRel = HashMap<String, FileIO.TreeFile>()
            for (f in files) byRel[f.relPath] = f
            for (i in rels.indices) {
                val rel = rels[i]
                if (!sourceOk(byRel[rel], sizes[i])) {
                    autoCancelSendTask(mid, task, "源文件已被删除或已变动: $rel", s, item)
                    return
                }
            }
            L.log("续传文件夹 ${item.fileName}：复用校验清单（${rels.size} 个文件）")
        }
        val st = ServeState(mid, item, treeUri)
        for (f in files) st.fileByRel[f.relPath] = f
        if (task != null) st.state = task.optString("state", ACTIVE)
        serves[mid] = st
        // 先把先前遗留的 dir_pull（serve 未起时到达的）搬进来
        pendingPulls.remove(mid)?.let { pre ->
            while (true) {
                val p0 = pre.poll() ?: break
                if (!st.pulls.contains(p0)) st.pulls.offer(p0)
            }
        }
        val agg = DirProgress(L, item, item.fileSize)
        try {
            L.sendOrDrop(
                s,
                Protocol.dirManifest(mid, item.fileName, rels.size, totalSize, rels, sizes, shas, skipped),
                "dir_manifest"
            )
            L.log("已发送文件夹校验清单 ${item.fileName}（${rels.size} 个文件，SHA-256）→ 等对端按清单拉取")
            while (st.state == ACTIVE) {
                if (L.cancelled.contains(mid)) {
                    st.state = CANCELLED
                    break
                }
                val cs = L.sessionForPending(item.peerIp)
                if (cs == null || cs.closed) {
                    L.log("文件夹拉取会话断开，任务保留待续传: ${item.fileName}")
                    break
                }
                val p: String = try {
                    st.pulls.poll(200L, TimeUnit.MILLISECONDS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } ?: continue
                val idx = rels.indexOf(p)
                if (idx < 0) {
                    L.log("忽略未知成员的拉取请求: $p")
                    continue
                }
                val f = st.fileByRel[p]
                val wantSize = sizes[idx]
                if (!sourceOk(f, wantSize)) {
                    autoCancelSendTask(mid, task, "源文件已被删除或已变动: $p", s, item)
                    break
                }
                val ff = f!!
                var fileSize = wantSize
                if (fileSize < 0L) {
                    val q = runCatching { FileIO.querySize(L.ctx, ff.uri) }.getOrDefault(-1L)
                    if (q >= 0L) fileSize = q else fileSize = ff.size
                }
                val member = MsgItem(
                    mid = memberMid(mid, p), dir = Dir.SELF, kind = Kind.FILE,
                    fileName = p.substringAfterLast('/'), fileSize = fileSize,
                    filePath = ff.uri.toString(), localUri = ff.uri.toString(),
                    progress = 0, peerIp = item.peerIp
                )
                L.log("对端拉取文件夹成员 $p（${item.fileName}）")
                try {
                    L.doSendFile(ff.uri, member, p, mid, agg, throwOnFail = true, resumable = true)
                } catch (se: SourceError) {
                    autoCancelSendTask(mid, task, "源文件读取失败（可能已被删除）: $p", s, item)
                    break
                } catch (be: BusyError) {
                    L.log("对端忙，文件夹 ${item.fileName} 暂停本轮供应，留待发队列")
                    break
                } catch (t: Throwable) {
                    // 网络/落盘异常：任务保持 active，待重连后按清单续传
                    L.log("发送文件夹成员 $p 失败（任务保留续传）: $t")
                    break
                }
            }
        } catch (t: Throwable) {
            L.log("发送文件夹清单失败 ${item.fileName}: $t")
        } finally {
            serves.remove(mid, st)
        }
    }

    /** 发送端自动取消任务（源文件被删/变动、读取失败） */
    private fun autoCancelSendTask(mid: String, taskIn: JSONObject?, reason: String, s: Link.Session?, item: MsgItem?) {
        val store = L.store
        var t = store?.getDirTask(mid) ?: taskIn
        if (t == null) {
            t = buildTask(
                mid, ROLE_SEND, item?.peerIp ?: "", item?.fileName ?: "folder",
                item?.filePath ?: "", emptyList(), emptyList(), emptyList(), 0, item?.fileSize ?: 0L
            )
        }
        t.put("state", CANCELLED)
        t.put("reason", reason)
        t.put("updatedAt", System.currentTimeMillis())
        store?.saveDirTask(t)
        store?.removePending(mid)
        serves[mid]?.let { it.state = CANCELLED; it.reason = reason }
        L.cancelled.add(mid)
        L.markCanceled(mid)
        val cs = s ?: runCatching { L.sessionByGroup(t.optString("peer", "")) }.getOrNull()
        if (cs != null && !cs.closed) {
            L.sendOrDrop(cs, Protocol.dirState(mid, CANCELLED, reason, false), "dir_state", quiet = true)
        }
        val u = sendBubble(mid, item, t).copy(
            status = Status.FAILED, text = reason, progress = t.optInt("pct", 0)
        )
        L.listener?.onMessageUpdated(u)
        L.log("文件夹任务自动取消（$reason）：${t.optString("name", "")}")
    }

    /** 发送端收到 dir_pull：核对任务/源文件后把拉取请求交给 serve 循环 */
    fun onPull(s: Link.Session, j: JSONObject) {
        val mid = j.optString("mid", "")
        val p = j.optString("p", "")
        if (mid.isEmpty() || p.isEmpty()) return
        val store = L.store
        val task = store?.getDirTask(mid)
        val st = serves[mid]
        if (task == null || ROLE_SEND != task.optString("role")) {
            L.log("收到未知目录任务的拉取请求 $p（mid=$mid），回已取消")
            L.sendOrDrop(s, Protocol.dirState(mid, CANCELLED, "任务不存在或已结束", false), "dir_state", quiet = true)
            return
        }
        val state = task.optString("state", "")
        if (CANCELLED == state) {
            L.sendOrDrop(s, Protocol.dirState(mid, CANCELLED, task.optString("reason", "已取消"), false), "dir_state", quiet = true)
            return
        }
        if (DONE == state) {
            L.sendOrDrop(s, Protocol.dirState(mid, DONE, "", false), "dir_state", quiet = true)
            return
        }
        // 找清单里该成员声明的大小
        var wantSize = Long.MIN_VALUE
        for (it in parseItems(task)) {
            if (p == it.optString("p", "")) {
                wantSize = it.optLong("s", -1L)
                break
            }
        }
        if (wantSize == Long.MIN_VALUE) {
            autoCancelSendTask(mid, task, "源文件已被删除或已变动: $p", s, null)
            return
        }
        if (st != null) {
            if (!sourceOk(st.fileByRel[p], wantSize)) {
                autoCancelSendTask(mid, task, "源文件已被删除或已变动: $p", s, st.item)
                return
            }
            if (!st.pulls.contains(p)) st.pulls.offer(p)
            return
        }
        // serve 循环还没起来（如刚重连/刚重启）：先把请求排队并触发恢复
        val q = pendingPulls.computeIfAbsent(mid) { LinkedBlockingQueue() }
        if (!q.contains(p)) q.offer(p)
        if (inFlight.contains(mid)) {
            // 本端这条目录正在收尾（旧一轮即将退出）：稍后自动恢复，不让对端干等成员超时
            scheduleResume(mid, task)
            return
        }
        resumeSendTask(task)
    }

    private val resumeScheduled = ConcurrentHashMap.newKeySet<String>()

    /** 等当前在途的旧一轮退出后自动恢复供清单（只排一次） */
    private fun scheduleResume(mid: String, task: JSONObject) {
        if (!resumeScheduled.add(mid)) return
        Thread({
            try {
                val deadline = System.currentTimeMillis() + 8000L
                while (System.currentTimeMillis() < deadline) {
                    if (L.isCanceled(mid)) return@Thread
                    if (!inFlight.contains(mid)) break
                    try { Thread.sleep(80L) } catch (ie: InterruptedException) { return@Thread }
                }
                val cur = serves[mid]
                val t = L.store?.getDirTask(mid) ?: task
                if (cur == null || cur.state != ACTIVE) resumeSendTask(t)
            } catch (_: Throwable) {
            } finally {
                resumeScheduled.remove(mid)
            }
        }, "pp-dirresume-$mid").apply { isDaemon = true }.start()
    }

    /** 发送端收到某成员结果回执（仅日志；回收/重发由接收端 pull 驱动决定） */
    fun onFileAck(j: JSONObject) {
        val mid = j.optString("mid", "")
        val p = j.optString("p", "")
        val ok = j.optBoolean("ok", false)
        val err = j.optString("err", "")
        if (!ok) L.log("对端校验成员未通过 $p（目录 $mid）：$err")
    }

    /** 发送端收到接收端回传的进度：更新发送端气泡 */
    fun onProgress(j: JSONObject) {
        val mid = j.optString("mid", "")
        if (mid.isEmpty()) return
        val done = j.optInt("done", 0)
        val bytes = j.optLong("bytes", 0L)
        val total = j.optInt("total", 0)
        val totalBytes = j.optLong("totalBytes", 0L)
        var pct = if (totalBytes > 0) ((bytes * 100) / totalBytes).toInt()
        else if (total > 0) (done * 100) / total else 0
        if (pct > 99 && done < total) pct = 99
        if (pct < 0) pct = 0
        val task = L.store?.getDirTask(mid) ?: return
        task.put("pct", pct)
        task.put("updatedAt", System.currentTimeMillis())
        val st = serves[mid]
        val u = sendBubble(mid, st?.item, task).copy(progress = pct, status = Status.SENDING)
        L.listener?.onMessageUpdated(u)
    }

    /** 清理该目录的旧流程成员回执登记（等价 Link.clearMemberAcks，LinkDir 不是 Link 内部类不能直接调成员扩展） */
    private fun clearDpAcks(mid: String) {
        if (mid.isEmpty()) return
        val it = L.dirMemberAck.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.startsWith("$mid\u0001")) it.remove()
        }
    }

    /** 发送端收到接收端 dir_done：全部成员拉取结束（含失败清单） */
    fun onDone(j: JSONObject) {
        val mid = j.optString("mid", "")
        if (mid.isEmpty()) return
        val ok = j.optBoolean("ok", false)
        val failed = dirStrList(j, "failed")
        val reason = j.optString("reason", "")
        val store = L.store
        val task = store?.getDirTask(mid) ?: return
        if (ROLE_SEND != task.optString("role")) return
        task.put("state", if (ok) DONE else FAILED)
        task.put("reason", if (ok) "" else reason.ifEmpty { "部分成员校验失败" })
        task.put("updatedAt", System.currentTimeMillis())
        if (!ok && failed.isNotEmpty()) task.put("failed", JSONArray(failed))
        store.saveDirTask(task)
        store.removePending(mid)
        if (ok) L.markFileDelivered(mid, task.optString("peer", ""))
        val st = serves[mid]
        if (st != null) st.state = if (ok) DONE else FAILED
        clearDpAcks(mid)
        val u = sendBubble(mid, st?.item, task)
        if (ok) {
            L.okUpdate(u.copy(progress = 100, status = Status.OK))
            L.endSpeed(mid)
        } else {
            val sb = StringBuilder("以下成员校验失败: ")
            for (i in 0 until minOf(5, failed.size)) {
                if (i > 0) sb.append("，")
                sb.append(failed[i])
            }
            if (failed.size > 5) sb.append(" 等 ${failed.size} 个")
            L.okUpdate(
                u.copy(
                    progress = task.optInt("pct", 0), status = Status.FAILED,
                    text = if (failed.isEmpty()) reason else sb.toString()
                )
            )
        }
        if (ok) {
            L.log("文件夹发送完成 ${task.optString("name", "folder")}（${task.optInt("fileCount", 0)} 个文件，全部校验通过）")
            val s = L.sessionByGroup(task.optString("peer", ""))
            if (s != null && !s.closed) {
                L.sendOrDrop(s, Protocol.dirState(mid, DONE, "", false), "dir_state", quiet = true)
            }
        } else {
            L.log("文件夹发送失败 ${task.optString("name", "folder")}")
        }
    }

    /** 发送端收到对端的状态通知：取消 / 完成 / 取消确认 */
    fun onState(s: Link.Session, j: JSONObject) {
        val mid = j.optString("mid", "")
        val state = j.optString("state", "")
        val reason = j.optString("reason", "")
        val ack = j.optBoolean("ack", false)
        if (mid.isEmpty()) return
        if (CANCELLED == state) {
            if (ack) {
                val t = L.store?.getDirTask(mid)
                if (t != null) {
                    t.put("cancelledAcked", true)
                    L.store?.saveDirTask(t)
                }
                return
            }
            autoCancelFromPeer(s, mid, reason)
            L.sendOrDrop(s, Protocol.dirState(mid, CANCELLED, reason, true), "dir_state", quiet = true)
            return
        }
        if (DONE == state) {
            val t = L.store?.getDirTask(mid)
            if (t != null && ROLE_SEND == t.optString("role") && DONE != t.optString("state")) {
                t.put("state", DONE)
                t.put("updatedAt", System.currentTimeMillis())
                L.store?.saveDirTask(t)
            }
        }
    }

    /** 对端单方取消：本端自动取消任务、清理并通知界面移除 */
    private fun autoCancelFromPeer(s: Link.Session, mid: String, reason: String?) {
        val store = L.store
        val task = store?.getDirTask(mid)
        val ps = pulls[mid]
        val st = serves[mid]
        val role = task?.optString("role") ?: (if (ps != null) ROLE_RECV else ROLE_SEND)
        val why = if (reason.isNullOrEmpty()) "对方已取消" else reason
        if (task != null) {
            task.put("state", CANCELLED)
            task.put("reason", why)
            task.put("cancelledAcked", true)
            task.put("updatedAt", System.currentTimeMillis())
            store?.saveDirTask(task)
            store?.removePending(mid)
            L.cancelled.add(mid)
            L.markCanceled(mid)
        }
        if (ROLE_RECV == role) {
            // 本端在按清单接收：停拉取、删未完成目录、移除气泡、放槽
            if (ps != null) {
                ps.state = CANCELLED
                ps.reason = why
                pulls.remove(mid, ps)
                ps.thread?.interrupt()
            }
            val dirRx = synchronized(L.dirMap) { L.dirMap[mid] }
            deleteRecvDir(mid, dirRx, ps?.dir?.desc ?: task?.optString("path", "").orEmpty())
            L.releaseTask(mid, false)
            L.listener?.onMessageRemoved(mid)
            L.log("对方已取消文件夹接收任务 $mid（$why），已清理半成品")
        } else {
            if (st != null) {
                st.state = CANCELLED
                st.reason = why
            }
            store?.removePending(mid)
            L.listener?.onMessageRemoved(mid)
            L.log("对方已取消文件夹接收，本端发送任务自动取消 $mid（$why）")
        }
    }

    /** 清理接收端未完成目录：停成员接收、删已收文件与半成品、删内存记录 */
    private fun deleteRecvDir(mid: String, dirRx: DirRx?, pathHint: String) {
        val active = synchronized(L.rxMap) {
            val list = L.rxMap.values.filter { it.dirId == mid }.toList()
            for (r in list) L.rxMap.remove(r.mid)
            list
        }
        for (r in active) runCatching { L.cancelRx(r) }
        val uris = LinkedHashSet<String>()
        synchronized(L.dirMap) { L.dirMap.remove(mid) }
        if (dirRx != null) {
            synchronized(dirRx) {
                uris.addAll(dirRx.receivedUris)
                uris.addAll(dirRx.memberUris.values)
            }
        }
        for (u in uris) if (u.isNotEmpty()) runCatching { FileIO.deletePartial(L.ctx, u) }
        // 删成员半成品注册项
        val task = L.store?.getDirTask(mid)
        if (task != null) {
            for (it in parseItems(task)) {
                val mm = memberMid(mid, it.optString("p", ""))
                L.store?.removePartial(mm)
            }
        }
        // 若 pathHint 是真实文件系统目录：整目录递归删除
        if (pathHint.isNotEmpty() && pathHint.startsWith("/")) {
            runCatching {
                val f = File(pathHint)
                if (f.isDirectory) f.deleteRecursively()
            }
        }
    }

    /**
     * 本端用户取消（cancelFile 入口）：dp 目录任务 → 持久化墓碑 + 通知对端 + 清理。
     * @return true 表示该 mid 属于 dp 目录任务并已处理；false 交给旧流程
     */
    fun handleCancelFile(mid: String): Boolean {
        val store = L.store
        var task = store?.getDirTask(mid)
        val ps = pulls[mid]
        val st = serves[mid]
        if (task == null && ps == null && st == null) return false
        val role = task?.optString("role") ?: (if (ps != null) ROLE_RECV else ROLE_SEND)
        val peer = task?.optString("peer") ?: ps?.peer ?: st?.item?.peerIp ?: ""
        if (task == null) {
            task = buildTask(
                mid, role, peer,
                ps?.name ?: st?.item?.fileName ?: "folder",
                ps?.dir?.desc ?: st?.treeUri?.toString() ?: "",
                emptyList(), emptyList(), emptyList(), 0, 0L
            )
        }
        task.put("state", CANCELLED)
        task.put("reason", "已取消")
        task.put("cancelledAcked", false)
        task.put("updatedAt", System.currentTimeMillis())
        store?.saveDirTask(task)
        store?.removePending(mid)
        L.cancelled.add(mid)
        L.markCanceled(mid)
        val s = runCatching { L.sessionByGroup(peer) }.getOrNull()
        if (s != null && !s.closed) {
            L.sendOrDrop(s, Protocol.dirState(mid, CANCELLED, "已取消", false), "dir_state", quiet = true)
        }
        if (ROLE_RECV == role) {
            if (ps != null) {
                ps.state = CANCELLED
                ps.reason = "已取消"
                pulls.remove(mid, ps)
                ps.thread?.interrupt()
            }
            val dirRx = synchronized(L.dirMap) { L.dirMap[mid] }
            deleteRecvDir(mid, dirRx, ps?.dir?.desc ?: task.optString("path", ""))
            L.releaseTask(mid, false)
            L.listener?.onMessageRemoved(mid)
            L.log("已取消文件夹接收任务 $mid（删除未完成目录）")
        } else {
            if (st != null) {
                st.state = CANCELLED
                st.reason = "已取消"
            }
            L.listener?.onMessageRemoved(mid)
            L.log("已取消文件夹发送任务 $mid（已通知对端）")
        }
        return true
    }

    // ==================== 接收端 ====================

    private class MemberResult(val p: String, val ok: Boolean, val err: String)

    private class PullState(val mid: String, val peer: String, val name: String, val dir: DirRx) {
        val rels = ArrayList<String>()
        val sizeByRel = HashMap<String, Long>()
        val shaByRel = HashMap<String, String>()
        val done = LinkedHashSet<String>()
        val attempts = HashMap<String, Int>()
        val failed = ArrayList<String>()
        val results = LinkedBlockingQueue<MemberResult>()
        @Volatile var totalSize: Long = 0L
        @Volatile var bytesDone: Long = 0L
        var lastPct: Int = -1
        @Volatile var state: String = ACTIVE
        @Volatile var reason: String = ""
        @Volatile var thread: Thread? = null
    }

    /** 接收端收到 dir_manifest：建/复用任务与目录、持久化清单、启动拉取循环 / 或回状态 */
    fun onManifest(s: Link.Session, j: JSONObject) {
        val store = L.store ?: return
        val mid = j.optString("mid", "")
        val name = j.optString("name", "folder")
        val count = j.optInt("fileCount", 0)
        val total = j.optLong("totalSize", 0L)
        val skipped = j.optInt("skipped", 0)
        if (mid.isEmpty()) return
        val rels = dirStrList(j, "list")
        val sizes = dirLongList(j, "sizes")
        val shas = dirStrList(j, "sha")
        if (rels.isEmpty() && count > 0) {
            L.log("收到文件夹清单但缺少成员列表，忽略本次清单: $name")
            return
        }
        // 已有任务的终态/墓碑核对
        val task = store.getDirTask(mid)
        if (task != null) {
            val state = task.optString("state", "")
            val role = task.optString("role", "")
            if (CANCELLED == state && ROLE_RECV == role) {
                // 本端此前已取消（可能是离线取消）：告知发送端
                L.sendOrDrop(
                    s, Protocol.dirState(mid, CANCELLED, task.optString("reason", "已取消"), false),
                    "dir_state", quiet = true
                )
                return
            }
            if (DONE == state && ROLE_RECV == role) {
                // 本端此前已收齐：直接宣告完成
                L.sendOrDrop(s, Protocol.dirDone(mid, true, emptyList(), ""), "dir_done", quiet = true)
                return
            }
        }
        try {
            if (rels.isEmpty()) {
                // 空目录：直接完成
                L.sendOrDrop(s, Protocol.dirDone(mid, true, emptyList(), ""), "dir_done", quiet = true)
                return
            }
            // 已在拉取中（同 mid 重复 manifest）：让当前循环继续，不重复起线程
            val live = pulls[mid]
            if (live != null && live.state == ACTIVE) {
                L.log("收到重复的文件夹清单 $name（mid=$mid），沿用进行中的拉取任务")
                return
            }
            // 单任务槽
            if (!L.claimTask(mid, s.remoteIp, "recv", "文件夹 $name")) {
                val holder = L.taskHolder()
                L.log("本机正忙（$holder），回 busy 拒绝接收文件夹 $name（mid=$mid）")
                L.markDirBusy(mid)
                L.sendOrDrop(s, Protocol.busy(mid, name, holder, "dir"), "busy", quiet = true)
                return
            }
            val dir: DirRx = synchronized(L.dirMap) {
                var d = L.dirMap[mid]
                if (d == null) {
                    val folder = FileIO.uniqueFolderName(L.ctx, L.segSanitize(name))
                    d = DirRx(
                        mid, name, s.remoteIp, count, total, folder,
                        "下载/${FileIO.DOWNLOAD_SUBDIR}/$folder"
                    )
                    L.dirMap[mid] = d
                }
                d
            }
            // 已完成成员（断线续传）：从持久化任务取
            val prevDone = HashSet<String>()
            if (task != null && ROLE_RECV == task.optString("role")) {
                prevDone.addAll(dirStrList(task, "done"))
            }
            // 已完成成员必须在盘且大小对；不一致则从已完成集合剔除重拉
            val completed = HashSet<String>()
            var bytesDone = 0L
            for (i in rels.indices) {
                val p = rels[i]
                val sz = sizes.getOrElse(i) { -1L }
                val uri = synchronized(dir) { dir.memberUris[p] }
                val onDisk = if (uri != null) L.uriSize(uri) else -1L
                if (p in prevDone && onDisk >= 0L && (sz < 0L || onDisk == sz)) {
                    completed.add(p)
                    if (sz > 0L) bytesDone += sz
                }
            }
            synchronized(dir) {
                dir.count = count
                dir.total = total
                dir.skipped = skipped
                dir.doneFiles = completed.size
                dir.doneBytes = bytesDone
                dir.failed = false
                dir.lastPct = -1
                dir.lastActivity = System.currentTimeMillis()
                dir.finished = false
                dir.got.clear()
                dir.got.addAll(completed)
                dir.bad.clear()
                dir.expect = HashSet(rels)
                dir.expectSizes.clear()
                for (i in rels.indices) dir.expectSizes[rels[i]] = sizes.getOrElse(i) { -1L }
            }
            val ps = PullState(mid, s.remoteIp, name, dir)
            ps.totalSize = total
            ps.bytesDone = bytesDone
            for (i in rels.indices) {
                val p = rels[i]
                ps.rels.add(p)
                ps.sizeByRel[p] = sizes.getOrElse(i) { -1L }
                ps.shaByRel[p] = shas.getOrElse(i) { "" }
                if (p in completed) ps.done.add(p)
            }
            // 持久化任务
            val nt = buildTask(mid, ROLE_RECV, s.remoteIp, name, dir.desc, rels, sizes, shas, skipped, total)
            nt.put("done", JSONArray(completed.toList()))
            nt.put("bytesDone", bytesDone)
            nt.put("pct", if (total > 0) ((bytesDone * 100) / total).toInt() else 0)
            if (task != null) nt.put("createdAt", task.optLong("createdAt", System.currentTimeMillis()))
            store.saveDirTask(nt)
            // 气泡
            val pct = if (total > 0) ((bytesDone * 100) / total).toInt() else 0
            val m = MsgItem(
                mid = mid, dir = Dir.PEER, kind = Kind.FILE, fileName = name,
                fileSize = total, filePath = dir.desc, progress = pct,
                isDir = true, dirCount = count, ts = System.currentTimeMillis(),
                status = Status.SENDING, peerIp = dir.peerIp
            )
            L.emit(m)
            L.log("收到文件夹校验清单 $name（${rels.size} 个文件，" +
                (if (completed.isEmpty()) "从头拉取" else "续传：已有 ${completed.size} 个") + "）")
            if (pulls.putIfAbsent(mid, ps) != null) {
                L.log("拉取任务已存在（mid=$mid），忽略本次清单启动")
                return
            }
            ps.lastPct = pct
            startPullThread(ps)
        } catch (t: Throwable) {
            L.log("创建清单接收任务失败: $t")
            L.releaseTask(mid, false)
            L.sendOrDrop(s, Protocol.dirState(mid, FAILED, "本端创建接收任务失败", false), "dir_state", quiet = true)
        }
    }

    private fun startPullThread(ps: PullState) {
        val t = Thread({ pullLoop(ps) }, "pp-dirpull-${ps.mid}")
        t.isDaemon = true
        ps.thread = t
        t.start()
    }

    private fun memberWaitMs(size: Long): Long {
        val extra = if (size > 0) (size / (1024L * 1024L)) * 4000L else 0L
        return MEMBER_WAIT_MIN_MS + extra
    }

    private fun sessionAlive(ps: PullState): Boolean {
        val s = L.sessionForPending(ps.peer)
        return s != null && !s.closed
    }

    private fun pullLoop(ps: PullState) {
        val mid = ps.mid
        try {
            L.log("开始按清单拉取文件夹 ${ps.name}（${ps.rels.size} 个文件）")
            while (ps.state == ACTIVE) {
                val s = L.sessionForPending(ps.peer)
                if (s == null || s.closed) {
                    L.log("文件夹拉取会话断开，任务保留待续传: ${ps.name}（已完成 ${ps.done.size}/${ps.rels.size}）")
                    return
                }
                var next: String? = null
                for (rel in ps.rels) {
                    if (rel !in ps.done && rel !in ps.failed) { next = rel; break }
                }
                if (next == null) {
                    finishPull(ps, true)
                    return
                }
                val want = ps.sizeByRel[next] ?: -1L
                if (!L.sendOrDrop(s, Protocol.dirPull(mid, next), "dir_pull", quiet = true)) {
                    L.log("发送 dir_pull 失败: ${ps.name}")
                    return
                }
                val deadline = System.currentTimeMillis() + memberWaitMs(want)
                var res: MemberResult? = null
                while (ps.state == ACTIVE) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0L) break
                    val r: MemberResult = try {
                        ps.results.poll(minOf(left, 500L), TimeUnit.MILLISECONDS)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    } ?: run {
                        if (!sessionAlive(ps)) {
                            L.log("文件夹拉取会话断开，任务保留待续传: ${ps.name}")
                            return
                        }
                        continue
                    }
                    if (next != r.p) continue
                    res = r
                    break
                }
                if (ps.state != ACTIVE) return
                if (res == null || !res.ok) {
                    val err = if (res == null) "等待成员超时" else res.err
                    cleanupBadMember(ps, next)
                    val cs = L.sessionForPending(ps.peer)
                    if (cs != null && !cs.closed) {
                        L.sendOrDrop(cs, Protocol.dirFileAck(mid, next, false, err), "dir_file_ack", quiet = true)
                    }
                    val att = (ps.attempts[next] ?: 0) + 1
                    ps.attempts[next] = att
                    if (att >= MAX_MEMBER_ATTEMPTS) {
                        ps.failed.add(next)
                        L.log("文件夹成员 $next 连续 $att 次校验失败，标记失败: $err")
                        persistPull(ps)
                    } else {
                        L.log("文件夹成员 $next 校验未通过（$err），第 ${att + 1} 次重拉")
                    }
                    if (res == null && !sessionAlive(ps)) return
                    continue
                }
                // 成功：记完成、持久化、回执+进度
                ps.done.add(next)
                ps.attempts.remove(next)
                val sz = ps.sizeByRel[next] ?: 0L
                if (sz > 0L) ps.bytesDone += sz
                synchronized(ps.dir) {
                    if (next !in ps.dir.got) ps.dir.got.add(next)
                    ps.dir.lastActivity = System.currentTimeMillis()
                }
                persistPull(ps)
                val cs = L.sessionForPending(ps.peer)
                if (cs != null && !cs.closed) {
                    L.sendOrDrop(cs, Protocol.dirFileAck(mid, next, true, ""), "dir_file_ack", quiet = true)
                    L.sendOrDrop(
                        cs, Protocol.dirProgress(mid, ps.done.size, ps.bytesDone, ps.rels.size, ps.totalSize),
                        "dir_progress", quiet = true
                    )
                }
                var pct = if (ps.totalSize > 0) ((ps.bytesDone * 100) / ps.totalSize).toInt()
                else (ps.done.size * 100) / maxOf(1, ps.rels.size)
                if (pct > 99 && ps.done.size < ps.rels.size) pct = 99
                if (pct != ps.lastPct) {
                    ps.lastPct = pct
                    L.listener?.onMessageUpdated(recvBubble(ps).copy(progress = pct, status = Status.SENDING))
                }
                L.log("文件夹成员 $next 校验通过（${ps.done.size}/${ps.rels.size}）")
            }
        } catch (t: Throwable) {
            L.log("文件夹拉取循环异常 ${ps.name}: $t")
            ps.state = FAILED
            ps.reason = "拉取异常: $t"
            runCatching { persistPull(ps) }
        }
    }

    private fun recvBubble(ps: PullState): MsgItem = MsgItem(
        mid = ps.mid, dir = Dir.PEER, kind = Kind.FILE, fileName = ps.name,
        fileSize = ps.totalSize, filePath = ps.dir.desc, progress = 0,
        isDir = true, dirCount = ps.rels.size, peerIp = ps.dir.peerIp
    )

    /** 拉取进度与完成标记持久化 */
    private fun persistPull(ps: PullState) {
        val store = L.store ?: return
        val t = store.getDirTask(ps.mid) ?: return
        t.put("state", ps.state)
        t.put("reason", ps.reason)
        t.put("done", JSONArray(ps.done.toList()))
        t.put("bytesDone", ps.bytesDone)
        val pct = if (ps.totalSize > 0) ((ps.bytesDone * 100) / ps.totalSize).toInt() else 0
        t.put("pct", minOf(100, pct))
        if (ps.failed.isNotEmpty()) t.put("failed", JSONArray(ps.failed.toList()))
        t.put("updatedAt", System.currentTimeMillis())
        store.saveDirTask(t)
    }

    /** 校验失败成员/超时成员的清理：删掉落盘文件/半成品，清掉目录记账，允许重拉同名成员落回原路径 */
    private fun cleanupBadMember(ps: PullState, rel: String) {
        val mm = memberMid(ps.mid, rel)
        // 若该成员还在接收通道中：停掉并删半成品
        val live = synchronized(L.rxMap) { L.rxMap.remove(mm) }
        if (live != null) runCatching { L.cancelRx(live) }
        runCatching {
            val uri = synchronized(ps.dir) { ps.dir.memberUris.remove(rel) }
            if (!uri.isNullOrEmpty()) {
                FileIO.deletePartial(L.ctx, uri)
                synchronized(ps.dir) { ps.dir.receivedUris.remove(uri) }
            }
        }
        runCatching {
            L.store?.removePartial(mm)
            L.store?.getPartial(mm)?.optString("uri")?.takeIf { it.isNotEmpty() }?.let {
                FileIO.deletePartial(L.ctx, it)
            }
        }
        synchronized(ps.dir) {
            ps.dir.got.remove(rel)
            ps.dir.bad.remove(rel)
            runCatching { ps.dir.usedSanitizedRel.remove(FileIO.sanitizeRelPath(rel)) }
            ps.dir.finished = false
        }
    }

    /** 清单拉取全部结束：落完成标记、回 dir_done、更新气泡、放槽 */
    private fun finishPull(ps: PullState, allAttempted: Boolean) {
        val allOk = ps.failed.isEmpty()
        ps.state = if (allOk) DONE else FAILED
        ps.reason = if (allOk) "" else "部分成员校验失败"
        pulls.remove(ps.mid, ps)
        persistPull(ps)
        val cs = L.sessionForPending(ps.peer)
        if (cs != null && !cs.closed) {
            L.sendOrDrop(
                cs, Protocol.dirProgress(ps.mid, ps.rels.size, ps.bytesDone, ps.rels.size, ps.totalSize),
                "dir_progress", quiet = true
            )
            L.sendOrDrop(cs, Protocol.dirDone(ps.mid, allOk, ps.failed, ps.reason), "dir_done", quiet = true)
        }
        synchronized(ps.dir) {
            ps.dir.finished = true
            ps.dir.finishedAt = System.currentTimeMillis()
            ps.dir.failed = !allOk
            ps.dir.doneFiles = ps.done.size
            ps.dir.doneBytes = ps.bytesDone
        }
        val u = recvBubble(ps)
        if (allOk) {
            L.okUpdate(u.copy(progress = 100, status = Status.OK))
            L.endSpeed(ps.mid)
        } else {
            val pct = if (ps.totalSize > 0) ((ps.bytesDone * 100) / ps.totalSize).toInt() else 0
            val sb = StringBuilder("以下成员校验失败: ")
            for (i in 0 until minOf(5, ps.failed.size)) {
                if (i > 0) sb.append("，")
                sb.append(ps.failed[i])
            }
            if (ps.failed.size > 5) sb.append(" 等 ${ps.failed.size} 个")
            L.okUpdate(u.copy(progress = minOf(99, pct), status = Status.FAILED, text = sb.toString()))
        }
        L.releaseTask(ps.mid, true)
        if (allOk) {
            L.log("文件夹接收完成 ${ps.name}（${ps.rels.size} 个文件，全部 SHA-256 校验通过）")
        } else {
            L.log("文件夹接收不完整 ${ps.name}：完成 ${ps.done.size}/${ps.rels.size}，失败 ${ps.failed.size}")
        }
    }

    /** 成员落盘结束（file_done 收尾后调用）：SHA-256 校验并投递给拉取循环 */
    fun onMemberDone(s: Link.Session, rx: Rx, ioOk: Boolean) {
        val ps = pulls[rx.dirId] ?: return // 旧推送流程（非 dp）
        val p = rx.relPath
        if (p.isEmpty()) return
        val uri = rx.uri
        if (uri.isNotEmpty()) {
            synchronized(ps.dir) {
                ps.dir.memberUris[p] = uri
                if (uri !in ps.dir.receivedUris) ps.dir.receivedUris.add(uri)
            }
        }
        var ok = ioOk
        var err = ""
        if (ok) {
            val disk = if (uri.isNotEmpty()) L.uriSize(uri) else -1L
            if (disk < 0L) {
                ok = false; err = "落盘文件不存在"
            } else if (rx.size >= 0L && disk != rx.size) {
                ok = false; err = "落盘大小不符"
            } else {
                val want = ps.shaByRel[p] ?: ""
                if (want.isNotEmpty()) {
                    try {
                        val got = sha256Of(uri)
                        if (!want.equals(got, ignoreCase = true)) {
                            ok = false; err = "SHA-256 校验不一致"
                        }
                    } catch (t: Throwable) {
                        ok = false; err = "校验失败: ${t.message}"
                    }
                }
            }
        } else {
            err = "落盘/字节数未过"
        }
        ps.results.offer(MemberResult(p, ok, err))
        L.log("清单成员接收 $p → ${if (ok) "SHA-256 校验通过" else "失败（$err）"}")
    }

    /** 会话就绪（握手/配对完成）：恢复持久化的 dp 目录任务（接收端续拉、发送端续供/重发墓碑） */
    fun onSessionReady(s: Link.Session?) {
        val store = L.store ?: return
        if (s == null) return
        for (t in store.loadDirTasks()) {
            val mid = t.optString("mid", "")
            val peer = t.optString("peer", "")
            val role = t.optString("role", "")
            val state = t.optString("state", "")
            val ts = L.sessionByGroup(peer)
            if (ts != s) continue
            if (ROLE_RECV == role) {
                if (CANCELLED == state || DONE == state || FAILED == state) continue
                if (pulls.containsKey(mid)) continue
                try {
                    resumeRecvTask(t)
                } catch (e: Throwable) {
                    L.log("恢复文件夹拉取任务失败 $mid: $e")
                }
            } else if (ROLE_SEND == role) {
                if (CANCELLED == state) {
                    if (!t.optBoolean("cancelledAcked", false)) {
                        L.sendOrDrop(
                            s, Protocol.dirState(mid, CANCELLED, t.optString("reason", "已取消"), false),
                            "dir_state", quiet = true
                        )
                    }
                    continue
                }
                if (ACTIVE == state) resumeSendTask(t)
            }
        }
    }

    /** 重启/重连后恢复接收端拉取（DirRx 可能已不在内存） */
    private fun resumeRecvTask(task: JSONObject) {
        val store = L.store ?: return
        val mid = task.optString("mid", "")
        val name = task.optString("name", "folder")
        val peer = task.optString("peer", "")
        val items = parseItems(task)
        if (items.isEmpty()) return
        if (!L.claimTask(mid, peer, "recv", "文件夹 $name")) return
        val rels = ArrayList<String>()
        val sizes = ArrayList<Long>()
        val shas = ArrayList<String>()
        for (it in items) {
            rels.add(it.optString("p", ""))
            sizes.add(it.optLong("s", -1L))
            shas.add(it.optString("h", ""))
        }
        val totalSize = task.optLong("totalSize", 0L)
        val dir: DirRx = synchronized(L.dirMap) {
            var d = L.dirMap[mid]
            if (d == null) {
                // 进程重启后内存目录已丢：重新建一个唯一目录（成员 URI 未知，全部重拉）
                val folder = FileIO.uniqueFolderName(L.ctx, L.segSanitize(name))
                d = DirRx(mid, name, peer, items.size, totalSize, folder, "下载/${FileIO.DOWNLOAD_SUBDIR}/$folder")
                L.dirMap[mid] = d
            }
            d
        }
        val ps = PullState(mid, peer, name, dir)
        ps.totalSize = totalSize
        val prevDone = HashSet<String>(dirStrList(task, "done"))
        var bytesDone = 0L
        val completed = HashSet<String>()
        for (i in rels.indices) {
            val p = rels[i]
            val sz = sizes[i]
            ps.rels.add(p)
            ps.sizeByRel[p] = sz
            ps.shaByRel[p] = shas[i]
            val uri = synchronized(dir) { dir.memberUris[p] }
            val onDisk = if (uri != null) L.uriSize(uri) else -1L
            if (p in prevDone && onDisk >= 0L && (sz < 0L || onDisk == sz)) {
                completed.add(p)
                ps.done.add(p)
                if (sz > 0L) bytesDone += sz
            }
        }
        ps.bytesDone = bytesDone
        synchronized(dir) {
            dir.count = items.size
            dir.total = totalSize
            dir.doneFiles = completed.size
            dir.doneBytes = bytesDone
            dir.failed = false
            dir.finished = false
            dir.lastActivity = System.currentTimeMillis()
            dir.got.clear()
            dir.got.addAll(completed)
            dir.bad.clear()
            dir.expect = HashSet(rels)
            dir.expectSizes.clear()
            for (i in rels.indices) dir.expectSizes[rels[i]] = sizes[i]
        }
        if (pulls.putIfAbsent(mid, ps) != null) return
        val pct = if (totalSize > 0) ((bytesDone * 100) / totalSize).toInt() else 0
        val m = MsgItem(
            mid = mid, dir = Dir.PEER, kind = Kind.FILE, fileName = name,
            fileSize = totalSize, filePath = dir.desc, progress = pct,
            isDir = true, dirCount = rels.size, ts = System.currentTimeMillis(),
            status = Status.SENDING, peerIp = peer
        )
        L.emit(m)
        ps.lastPct = pct
        L.log("恢复文件夹拉取任务 $name：已完成 ${completed.size}/${rels.size}")
        startPullThread(ps)
    }

    /**
     * 发送端恢复供应（重连/重启/收到 dir_pull 但 serve 未起）：
     * 避免重复入队（serves 活跃 / inFlight / 取消墓碑 都在则跳过），复用既有待发补发管线
     * （数据流量确认 → 串行队列 → doSendFolder → serveSendFolder 按持久化清单续供）。
     */
    fun resumeSendTask(task: JSONObject?) {
        val store = L.store ?: return
        if (task == null) return
        val mid = task.optString("mid", "")
        val peer = task.optString("peer", "")
        val path = task.optString("path", "")
        if (mid.isEmpty() || ACTIVE != task.optString("state", "")) return
        val cur = serves[mid]
        if (cur != null && cur.state == ACTIVE) return
        if (inFlight.contains(mid) || L.isCanceled(mid)) return
        if (path.isEmpty() || !isUriLike(path)) {
            autoCancelSendTask(mid, task, "源目录已不存在: $path", null, null)
            return
        }
        val uri = runCatching { Uri.parse(path) }.getOrNull()
        if (uri == null) {
            autoCancelSendTask(mid, task, "源目录已不存在: $path", null, null)
            return
        }
        var item = store.loadPending().firstOrNull { it.mid == mid }
        if (item == null) {
            item = MsgItem(
                mid = mid, dir = Dir.SELF, kind = Kind.FILE,
                fileName = task.optString("name", "folder"),
                fileSize = task.optLong("totalSize", 0L), filePath = path, localUri = path,
                progress = task.optInt("pct", 0), isDir = true,
                dirCount = task.optInt("fileCount", 0), status = Status.PENDING, peerIp = peer
            )
            store.addPending(item)
        }
        L.log("恢复文件夹发送任务 ${item.fileName}：走待发补发管线续供")
        L.resendPendingFile(uri, item)
    }
}

/** 该目录是否由 dp 清单拉取流程管理（LinkReceive.file_done 判定用；避免与局部变量 dir 重名） */
internal fun Link.isManagedByDp(dirMid: String): Boolean = this.dir.isManagedDir(dirMid)

/** dp 清单成员落盘收尾：SHA-256 校验并投递给拉取循环 */
internal fun Link.onDirMemberDone(s: Link.Session, rx: Rx, ioOk: Boolean) {
    this.dir.onMemberDone(s, rx, ioOk)
}