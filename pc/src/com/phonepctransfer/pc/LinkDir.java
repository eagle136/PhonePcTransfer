package com.phonepctransfer.pc;

import com.phonepctransfer.pc.Link.Session;
import com.phonepctransfer.pc.LinkReceive.DirRx;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 清单拉取式文件夹传输（dp 能力，PC 端）。
 *
 * 发送端：扫描目录生成清单（相对路径 / 大小 / 每个文件 SHA-256）→ 发 dir_manifest →
 *        等接收端逐个 dir_pull → 用现有成员发送管线供应该成员；接收端全部校验完成后回 dir_done。
 * 接收端：收 dir_manifest 建任务（持久化）→ 逐个 dir_pull 拉取 → 落盘后算 SHA-256 校验 →
 *        记完成标记并回 dir_file_ack / dir_progress → 全部完成发 dir_done。
 * 取消：任一方取消 → 任务状态 cancelled 落盘（墓碑）；在线立即 dir_state 通知对方自动取消并回确认，
 *      离线则对方重连续拉/续供时拿到 cancelled 标记自动取消并发取消通知。
 * 源文件被删：发送端在拉取前/发送中核对源文件存在与大小，发现被删/变动自动取消整个任务并通知接收端。
 */
final class LinkDir {

    static final String ROLE_SEND = "send";
    static final String ROLE_RECV = "recv";
    static final String ACTIVE = "active";
    static final String CANCELLED = "cancelled";
    static final String DONE = "done";
    static final String FAILED = "failed";

    /** 单个成员校验失败/超时的最大尝试次数 */
    static final int MAX_MEMBER_ATTEMPTS = 3;

    /** 接收端等一个成员收完的最短时限；超按文件大小放宽（每 MB 4s） */
    static final long MEMBER_WAIT_MIN_MS = 60_000L;

    private static final int BUFSZ = 1 << 20;

    private final Link L;

    /** 发送端：正在供应中的目录任务（serve 循环跑在发送串行队列线程上） */
    private final ConcurrentHashMap<String, ServeState> serves = new ConcurrentHashMap<String, ServeState>();
    /** 接收端：正在拉取的目录任务（pull 循环跑在独立 daemon 线程上） */
    private final ConcurrentHashMap<String, PullState> pulls = new ConcurrentHashMap<String, PullState>();
    /** 发送端还没进入 serve 循环时先到的 dir_pull 请求：mid → 待处理相对路径队列 */
    private final ConcurrentHashMap<String, LinkedBlockingQueue<String>> pendingPulls =
            new ConcurrentHashMap<String, LinkedBlockingQueue<String>>();

    LinkDir(Link L) {
        this.L = L;
    }

    // ==================== 工具 ====================

    static String sha256Hex(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[BUFSZ];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (Exception ignore) {
            }
        }
        return Link.hex(md.digest());
    }

    static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return Link.hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Link.newMid();
        }
    }

    /** 成员的确定性 mid：dirMid + 相对路径 → 32 位十六进制。断线重连后同一成员仍是同一 mid，半成品可按 mid 续传 */
    static String memberMid(String dirMid, String rel) {
        return md5Hex(dirMid + "|" + rel);
    }

    static List<String> strList(Object o) {
        List<String> out = new ArrayList<String>();
        if (o instanceof List) {
            for (Object x : (List<?>) o) {
                if (x != null) {
                    out.add(String.valueOf(x));
                }
            }
        }
        return out;
    }

    static List<Long> longList(Object o) {
        List<Long> out = new ArrayList<Long>();
        if (o instanceof List) {
            for (Object x : (List<?>) o) {
                long v = -1L;
                if (x instanceof Number) {
                    v = ((Number) x).longValue();
                } else if (x != null) {
                    try {
                        v = Long.parseLong(String.valueOf(x));
                    } catch (Exception ignore) {
                    }
                }
                out.add(Long.valueOf(v));
            }
        }
        return out;
    }

    static List<Map<String, Object>> parseItems(Map<String, Object> task) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        Object o = task == null ? null : task.get("items");
        if (o instanceof List) {
            for (Object x : (List<?>) o) {
                if (x instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) x;
                    out.add(m);
                }
            }
        }
        return out;
    }

    static Map<String, Object> buildTask(String mid, String role, String peer, String name, String path,
                                         List<String> rels, List<Long> sizes, List<String> shas,
                                         int skipped, long totalSize) {
        Map<String, Object> t = new LinkedHashMap<String, Object>();
        t.put("mid", mid);
        t.put("role", role);
        t.put("peer", peer == null ? "" : peer);
        t.put("name", name == null ? "folder" : name);
        t.put("path", path == null ? "" : path);
        t.put("state", ACTIVE);
        t.put("reason", "");
        t.put("cancelledAcked", Boolean.FALSE);
        t.put("skipped", Integer.valueOf(skipped));
        t.put("fileCount", Integer.valueOf(rels.size()));
        t.put("totalSize", Long.valueOf(totalSize));
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < rels.size(); i++) {
            Map<String, Object> it = new LinkedHashMap<String, Object>();
            it.put("p", rels.get(i));
            it.put("s", i < sizes.size() ? sizes.get(i) : Long.valueOf(-1L));
            it.put("h", i < shas.size() ? (shas.get(i) == null ? "" : shas.get(i)) : "");
            items.add(it);
        }
        t.put("items", items);
        t.put("done", new ArrayList<String>());
        t.put("bytesDone", Long.valueOf(0L));
        t.put("pct", Integer.valueOf(0));
        t.put("createdAt", Long.valueOf(System.currentTimeMillis()));
        t.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        return t;
    }

    /** 源文件一致性核对：存在、是普通文件、大小等于清单声明 */
    static boolean sourceOk(File dir, String rel, long wantSize) {
        File f = new File(dir, rel);
        return f.isFile() && (wantSize < 0L || f.length() == wantSize);
    }

    static boolean deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return true;
        }
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    deleteRecursively(c);
                }
            }
        }
        return f.delete();
    }

    /** 某成员 mid 是否属于某个 dp 目录任务：是则返回 {dirMid, relPath}，否则 null */
    String[] memberOfMid(String memberMid) {
        if (L.store == null || memberMid == null || memberMid.isEmpty()) {
            return null;
        }
        for (Map<String, Object> t : L.store.loadDirTasks()) {
            String mid = Json.str(t, "mid", "");
            for (Map<String, Object> it : parseItems(t)) {
                String p = Json.str(it, "p", "");
                if (memberMid.equals(memberMid(mid, p))) {
                    return new String[]{mid, p};
                }
            }
        }
        return null;
    }

    // ==================== 发送端 ====================

    static final class ServeState {
        final String mid;
        final Msg item;
        final File dir;
        final LinkedBlockingQueue<String> pulls = new LinkedBlockingQueue<String>();
        volatile String state = ACTIVE;
        volatile String reason = "";

        ServeState(String mid, Msg item, File dir) {
            this.mid = mid;
            this.item = item;
            this.dir = dir;
        }
    }

    private Msg sendBubble(String mid, Msg item, Map<String, Object> task) {
        Msg u = new Msg();
        u.mid = mid;
        u.peerIp = item != null ? item.peerIp : Json.str(task, "peer", "");
        u.dir = Msg.DIR_SELF;
        u.kind = Msg.KIND_FILE;
        u.fileName = item != null ? item.fileName : Json.str(task, "name", "folder");
        u.fileSize = item != null ? item.fileSize : Json.lng(task, "totalSize", 0L);
        u.filePath = item != null ? item.filePath : Json.str(task, "path", "");
        u.isDir = true;
        u.dirCount = item != null ? item.dirCount : Json.integer(task, "fileCount", 0);
        return u;
    }

    /**
     * 发送端新流程（dp）：生成/复用校验清单 → 发 dir_manifest → 等 dir_pull 逐个供应成员。
     * 跑在发送串行队列线程上（占用单任务槽直到结束/断线/取消）。
     */
    void serveSendFolder(File dir, Msg item, List<File> files, int skipped) {
        String mid = item.mid;
        if (L.isCanceled(mid, null)) {
            L.log("文件夹 " + item.fileName + " 已被取消，跳过后到的发送任务");
            if (L.store != null) {
                L.store.removePending(mid);
            }
            return;
        }
        Session s = L.sessionOf(item.peerIp);
        if (s == null) {
            L.setFileVote(Link.VOTE_NO_NETWORK, true, item.peerIp);
            if (L.store != null) {
                L.store.addPending(item);
            }
            return;
        }
        if (L.cancelled.contains(mid)) {
            L.cancelled.remove(mid);
            return;
        }
        // 任务已取消（墓碑）：告知对端并收尾
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        if (task != null && CANCELLED.equals(Json.str(task, "state", ""))
                && ROLE_SEND.equals(Json.str(task, "role", ""))) {
            L.log("文件夹任务 " + item.fileName + " 已是取消状态，不再发送");
            L.trySend(s, Protocol.dirState(mid, CANCELLED, Json.str(task, "reason", "已取消"), false));
            if (L.store != null) {
                L.store.removePending(mid);
            }
            return;
        }
        // 复用持久化清单（断线续传免重算 SHA-256）；否则现算
        List<String> rels = new ArrayList<String>();
        List<Long> sizes = new ArrayList<Long>();
        List<String> shas = new ArrayList<String>();
        long totalSize = 0L;
        if (task != null && ROLE_SEND.equals(Json.str(task, "role", ""))
                && dir.getAbsolutePath().equals(Json.str(task, "path", ""))) {
            List<Map<String, Object>> items = parseItems(task);
            if (!items.isEmpty()) {
                for (Map<String, Object> it : items) {
                    rels.add(Json.str(it, "p", ""));
                    long sz = Json.lng(it, "s", -1L);
                    sizes.add(Long.valueOf(sz));
                    shas.add(Json.str(it, "h", ""));
                    if (sz > 0) {
                        totalSize += sz;
                    }
                }
            }
        }
        boolean reused = !rels.isEmpty();
        if (!reused) {
            // 生成清单（SHA-256 需要读完每个文件）：先出「校验中」气泡
            rels.clear();
            sizes.clear();
            shas.clear();
            totalSize = 0L;
            L.log("开始生成文件夹校验清单 " + item.fileName + "（" + files.size() + " 个文件）");
            for (File f : files) {
                String rel = LinkNames.relPathOf(dir, f);
                long sz = f.length();
                String sha;
                try {
                    sha = sha256Hex(f);
                } catch (Throwable t) {
                    autoCancelSendTask(mid, task, "源文件读取失败（可能已被删除）: " + rel, s, item);
                    return;
                }
                rels.add(rel);
                sizes.add(Long.valueOf(sz));
                shas.add(sha);
                totalSize += sz;
            }
            task = buildTask(mid, ROLE_SEND, item.peerIp, item.fileName, dir.getAbsolutePath(),
                    rels, sizes, shas, skipped, totalSize);
            if (L.store != null) {
                L.store.saveDirTask(task);
            }
        } else {
            // 沿用旧清单：断线期间源文件被删/被改 → 自动取消任务
            for (int i = 0; i < rels.size(); i++) {
                String rel = rels.get(i);
                if (!sourceOk(dir, rel, sizes.get(i).longValue())) {
                    autoCancelSendTask(mid, task, "源文件已被删除或已变动: " + rel, s, item);
                    return;
                }
            }
            L.log("续传文件夹 " + item.fileName + "：复用校验清单（" + rels.size() + " 个文件）");
        }
        Map<String, File> fileByRel = new HashMap<String, File>();
        for (File f : files) {
            fileByRel.put(LinkNames.relPathOf(dir, f), f);
        }
        ServeState st = new ServeState(mid, item, dir);
        if (task != null) {
            st.state = Json.str(task, "state", ACTIVE);
        }
        serves.put(mid, st);
        // 先把先前遗留的 dir_pull（serve 未起时到达的）搬进来
        LinkedBlockingQueue<String> pre = pendingPulls.remove(mid);
        if (pre != null) {
            String p0 = pre.poll();
            while (p0 != null) {
                st.pulls.offer(p0);
                p0 = pre.poll();
            }
        }
        Link.DirProgress agg = L.new DirProgress(item, item.fileSize);
        try {
            L.trySend(s, Protocol.dirManifest(mid, item.fileName, rels.size(), totalSize,
                    rels, sizes, shas, skipped));
            L.log("已发送文件夹校验清单 " + item.fileName + "（" + rels.size() + " 个文件，SHA-256）→ 等对端按清单拉取");
            while (st.state == ACTIVE) {
                if (L.cancelled.contains(mid)) {
                    st.state = CANCELLED;
                    break;
                }
                Session cs = L.sessionOf(item.peerIp);
                if (cs == null || cs.closed) {
                    L.log("文件夹拉取会话断开，任务保留待续传: " + item.fileName);
                    break;
                }
                String p;
                try {
                    p = st.pulls.poll(200L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (p == null) {
                    continue;
                }
                int idx = rels.indexOf(p);
                if (idx < 0) {
                    L.log("忽略未知成员的拉取请求: " + p);
                    continue;
                }
                File f = fileByRel.get(p);
                long wantSize = sizes.get(idx).longValue();
                if (f == null || !f.isFile() || (wantSize >= 0L && f.length() != wantSize)) {
                    autoCancelSendTask(mid, task, "源文件已被删除或已变动: " + p, s, item);
                    break;
                }
                Msg member = new Msg();
                member.mid = memberMid(mid, p);
                member.peerIp = item.peerIp;
                member.dir = Msg.DIR_SELF;
                member.kind = Msg.KIND_FILE;
                member.fileName = f.getName();
                member.fileSize = f.length();
                member.filePath = f.getAbsolutePath();
                member.progress = 0;
                member.resumable = true;
                L.log("对端拉取文件夹成员 " + p + "（" + item.fileName + "）");
                try {
                    L.send.doSendFile(f, member, p, mid, agg, true);
                } catch (LinkSend.SourceException se) {
                    autoCancelSendTask(mid, task, "源文件读取失败（可能已被删除）: " + p, s, item);
                    break;
                } catch (LinkSend.BusyError be) {
                    L.log("对端忙，文件夹 " + item.fileName + " 暂停本轮供应，留待发队列");
                    break;
                } catch (Throwable t) {
                    // 网络/落盘异常：任务保持 active，待重连后按清单续传
                    L.log("发送文件夹成员 " + p + " 失败（任务保留续传）: " + t);
                    break;
                }
            }
        } catch (Throwable t) {
            L.log("发送文件夹清单失败 " + item.fileName + ": " + t);
        } finally {
            serves.remove(mid, st);
        }
    }

    /** 发送端自动取消任务（源文件被删/变动、读取失败） */
    private void autoCancelSendTask(String mid, Map<String, Object> task, String reason, Session s, Msg item) {
        Map<String, Object> t = L.store == null ? null : L.store.getDirTask(mid);
        if (t == null && task != null) {
            t = task;
        }
        if (t == null) {
            t = buildTask(mid, ROLE_SEND, item != null ? item.peerIp : "", item != null ? item.fileName : "folder",
                    item != null ? item.filePath : "", new ArrayList<String>(), new ArrayList<Long>(),
                    new ArrayList<String>(), 0, item != null ? item.fileSize : 0L);
        }
        t.put("state", CANCELLED);
        t.put("reason", reason);
        t.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        if (L.store != null) {
            L.store.saveDirTask(t);
            L.store.removePending(mid);
        }
        ServeState st = serves.get(mid);
        if (st != null) {
            st.state = CANCELLED;
            st.reason = reason;
        }
        L.cancelled.add(mid);
        L.markCanceled(mid);
        Session cs = s != null ? s : L.sessionOf(Json.str(t, "peer", ""));
        if (cs != null) {
            L.trySend(cs, Protocol.dirState(mid, CANCELLED, reason, false));
        }
        Msg u = sendBubble(mid, item, t);
        u.status = Msg.ST_FAILED;
        u.text = reason;
        u.progress = Json.integer(t, "pct", 0);
        if (L.listener != null) {
            L.listener.onMessageUpdated(u);
        }
        L.log("文件夹任务自动取消（" + reason + "）：" + Json.str(t, "name", ""));
    }

    /** 发送端收到 dir_pull：核对任务/源文件后把拉取请求交给 serve 循环 */
    void onPull(Session s, Map<String, Object> j) {
        String mid = Json.str(j, "mid", "");
        String p = Json.str(j, "p", "");
        if (mid.isEmpty() || p.isEmpty()) {
            return;
        }
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        ServeState st = serves.get(mid);
        if (task == null || !ROLE_SEND.equals(Json.str(task, "role", ""))) {
            L.log("收到未知目录任务的拉取请求 " + p + "（mid=" + mid + "），回已取消");
            L.trySend(s, Protocol.dirState(mid, CANCELLED, "任务不存在或已结束", false));
            return;
        }
        String state = Json.str(task, "state", "");
        if (CANCELLED.equals(state)) {
            L.trySend(s, Protocol.dirState(mid, CANCELLED, Json.str(task, "reason", "已取消"), false));
            return;
        }
        if (DONE.equals(state)) {
            L.trySend(s, Protocol.dirState(mid, DONE, "", false));
            return;
        }
        File dir = new File(Json.str(task, "path", ""));
        long wantSize = -1L;
        for (Map<String, Object> it : parseItems(task)) {
            if (p.equals(Json.str(it, "p", ""))) {
                wantSize = Json.lng(it, "s", -1L);
                break;
            }
        }
        if (wantSize == Long.MIN_VALUE || !sourceOk(dir, p, wantSize)) {
            autoCancelSendTask(mid, task, "源文件已被删除或已变动: " + p, s, null);
            return;
        }
        if (st == null) {
            // serve 循环还没起来（如刚重连/刚重启）：先把请求排队并触发恢复
            LinkedBlockingQueue<String> q = pendingPulls.get(mid);
            if (q == null) {
                LinkedBlockingQueue<String> nq = new LinkedBlockingQueue<String>();
                LinkedBlockingQueue<String> prev = pendingPulls.putIfAbsent(mid, nq);
                q = prev != null ? prev : nq;
            }
            q.offer(p);
            resumeSendTask(task);
            return;
        }
        st.pulls.offer(p);
    }

    /** 发送端收到某成员结果回执（仅日志；回收/重发由接收端 pull 驱动决定） */
    void onFileAck(Map<String, Object> j) {
        String mid = Json.str(j, "mid", "");
        String p = Json.str(j, "p", "");
        boolean ok = Json.bool(j, "ok", false);
        String err = Json.str(j, "err", "");
        if (!ok) {
            L.log("对端校验成员未通过 " + p + "（目录 " + mid + "）：" + err);
        }
    }

    /** 发送端收到接收端回传的进度：更新发送端气泡 */
    void onProgress(Map<String, Object> j) {
        String mid = Json.str(j, "mid", "");
        if (mid.isEmpty()) {
            return;
        }
        int done = Json.integer(j, "done", 0);
        long bytes = Json.lng(j, "bytes", 0L);
        int total = Json.integer(j, "total", 0);
        long totalBytes = Json.lng(j, "totalBytes", 0L);
        int pct = totalBytes > 0 ? (int) ((bytes * 100) / totalBytes)
                : (total > 0 ? (done * 100) / total : 0);
        if (pct > 99 && done < total) {
            pct = 99;
        }
        if (pct < 0) {
            pct = 0;
        }
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        if (task == null) {
            return;
        }
        task.put("pct", Integer.valueOf(pct));
        task.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        ServeState st = serves.get(mid);
        Msg base = st != null ? st.item : null;
        Msg u = sendBubble(mid, base, task);
        u.progress = pct;
        u.status = Msg.ST_SENDING;
        if (L.listener != null) {
            L.listener.onMessageUpdated(u);
        }
    }

    /** 发送端收到接收端 dir_done：全部成员拉取结束（含失败清单） */
    void onDone(Map<String, Object> j) {
        String mid = Json.str(j, "mid", "");
        if (mid.isEmpty()) {
            return;
        }
        boolean ok = Json.bool(j, "ok", false);
        List<String> failed = strList(j.get("failed"));
        String reason = Json.str(j, "reason", "");
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        if (task == null || !ROLE_SEND.equals(Json.str(task, "role", ""))) {
            return;
        }
        task.put("state", ok ? DONE : FAILED);
        task.put("reason", ok ? "" : (reason.isEmpty() ? "部分成员校验失败" : reason));
        task.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        if (!ok && !failed.isEmpty()) {
            task.put("failed", failed);
        }
        if (L.store != null) {
            L.store.saveDirTask(task);
            L.store.removePending(mid);
        }
        if (ok) {
            L.send.markFileDelivered(mid, Json.str(task, "peer", ""));
        }
        ServeState st = serves.get(mid);
        if (st != null) {
            st.state = ok ? DONE : FAILED;
        }
        L.clearMemberAcks(mid);
        Msg u = sendBubble(mid, st != null ? st.item : null, task);
        if (ok) {
            u.progress = 100;
            u.status = Msg.ST_OK;
            Speeds.end(mid);
        } else {
            u.progress = Json.integer(task, "pct", 0);
            u.status = Msg.ST_FAILED;
            StringBuilder sb = new StringBuilder("以下成员校验失败: ");
            for (int i = 0; i < Math.min(5, failed.size()); i++) {
                if (i > 0) {
                    sb.append("，");
                }
                sb.append(failed.get(i));
            }
            if (failed.size() > 5) {
                sb.append(" 等 ").append(failed.size()).append(" 个");
            }
            u.text = failed.isEmpty() ? reason : sb.toString();
        }
        if (L.listener != null) {
            L.listener.onMessageUpdated(u);
        }
        if (ok) {
            L.log("文件夹发送完成 " + Json.str(task, "name", "folder") + "（"
                    + Json.integer(task, "fileCount", 0) + " 个文件，全部校验通过）");
            // 通知对端：本端已落完成标记
            Session s = L.sessionByGroup(Json.str(task, "peer", ""));
            if (s != null) {
                L.trySend(s, Protocol.dirState(mid, DONE, "", false));
            }
        } else {
            L.log("文件夹发送失败 " + Json.str(task, "name", "folder") + "：" + u.text);
        }
    }

    /** 发送端收到对端的状态通知：取消 / 完成 / 取消确认 */
    void onState(Session s, Map<String, Object> j) {
        String mid = Json.str(j, "mid", "");
        String state = Json.str(j, "state", "");
        String reason = Json.str(j, "reason", "");
        boolean ack = Json.bool(j, "ack", false);
        if (mid.isEmpty()) {
            return;
        }
        if (CANCELLED.equals(state)) {
            if (ack) {
                // 对端确认收到「已取消」通知：清墓碑确认标记
                Map<String, Object> t = L.store == null ? null : L.store.getDirTask(mid);
                if (t != null) {
                    t.put("cancelledAcked", Boolean.TRUE);
                    if (L.store != null) {
                        L.store.saveDirTask(t);
                    }
                }
                return;
            }
            // 对端单方取消：本端自动取消（在线即收，离线时对端重连发起拉取/取消通知时也会收到）
            autoCancelFromPeer(s, mid, reason);
            L.trySend(s, Protocol.dirState(mid, CANCELLED, reason, true));
            return;
        }
        if (DONE.equals(state)) {
            // 对端已落完成标记（本端 dir_done 已处理过则幂等）
            Map<String, Object> t = L.store == null ? null : L.store.getDirTask(mid);
            if (t != null && ROLE_SEND.equals(Json.str(t, "role", ""))
                    && !DONE.equals(Json.str(t, "state", ""))) {
                t.put("state", DONE);
                t.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
                if (L.store != null) {
                    L.store.saveDirTask(t);
                }
            }
        }
    }

    /** 对端单方取消：本端自动取消任务、清理并通知界面移除 */
    private void autoCancelFromPeer(Session s, String mid, String reason) {
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        PullState ps = pulls.get(mid);
        ServeState st = serves.get(mid);
        String role = task != null ? Json.str(task, "role", "") : (ps != null ? ROLE_RECV : ROLE_SEND);
        String why = reason == null || reason.isEmpty() ? "对方已取消" : reason;
        if (task != null) {
            task.put("state", CANCELLED);
            task.put("reason", why);
            task.put("cancelledAcked", Boolean.TRUE);
            task.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
            if (L.store != null) {
                L.store.saveDirTask(task);
                L.store.removePending(mid);
            }
            L.cancelled.add(mid);
            L.markCanceled(mid);
            reason = why;
            reason = why;
        }
        if (ROLE_RECV.equals(role)) {
            // 本端在按清单接收：停拉取、删未完成目录、移除气泡、放槽
            if (ps != null) {
                ps.state = CANCELLED;
                ps.reason = why;
                pulls.remove(mid, ps);
                Thread t = ps.thread;
                if (t != null) {
                    t.interrupt();
                }
            }
            File folder = null;
            if (ps != null) {
                folder = ps.dir.folder;
                synchronized (L.dirMap) {
                    L.dirMap.remove(mid);
                }
            } else if (task != null) {
                folder = new File(Json.str(task, "path", ""));
            }
            if (folder != null) {
                deleteRecursively(folder);
            }
            L.releaseTask(mid, false);
            if (L.listener != null) {
                L.listener.onMessageRemoved(mid);
            }
            L.log("对方已取消文件夹接收任务 " + mid + "（" + why + "），已清理半成品");
        } else {
            if (st != null) {
                st.state = CANCELLED;
                st.reason = why;
            }
            if (L.store != null) {
                L.store.removePending(mid);
            }
            if (L.listener != null) {
                L.listener.onMessageRemoved(mid);
            }
            L.log("对方已取消文件夹接收，本端发送任务自动取消 " + mid + "（" + why + "）");
        }
    }

    /**
     * 本端用户取消（cancelFile 入口）：dp 目录任务 → 持久化墓碑 + 通知对端 + 清理。
     * @return true 表示该 mid 属于 dp 目录任务并已处理；false 交给旧流程
     */
    boolean handleCancelFile(String mid) {
        Map<String, Object> task = L.store == null ? null : L.store.getDirTask(mid);
        PullState ps = pulls.get(mid);
        ServeState st = serves.get(mid);
        if (task == null && ps == null && st == null) {
            return false;
        }
        String role = task != null ? Json.str(task, "role", "")
                : (ps != null ? ROLE_RECV : ROLE_SEND);
        String peer = task != null ? Json.str(task, "peer", "")
                : (ps != null ? ps.peer : (st != null ? st.item.peerIp : ""));
        if (task == null) {
            task = buildTask(mid, role, peer, ps != null ? ps.name : (st != null ? st.item.fileName : "folder"),
                    ps != null ? ps.dir.folder.getAbsolutePath()
                            : (st != null ? st.dir.getAbsolutePath() : ""),
                    new ArrayList<String>(), new ArrayList<Long>(), new ArrayList<String>(), 0, 0L);
        }
        task.put("state", CANCELLED);
        task.put("reason", "已取消");
        task.put("cancelledAcked", Boolean.FALSE);
        task.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        if (L.store != null) {
            L.store.saveDirTask(task);
            L.store.removePending(mid);
        }
        L.cancelled.add(mid);
        L.markCanceled(mid);
        Session s = L.sessionByGroup(peer);
        if (s != null) {
            L.trySend(s, Protocol.dirState(mid, CANCELLED, "已取消", false));
        }
        if (ROLE_RECV.equals(role)) {
            if (ps != null) {
                ps.state = CANCELLED;
                ps.reason = "已取消";
                pulls.remove(mid, ps);
                Thread t = ps.thread;
                if (t != null) {
                    t.interrupt();
                }
                synchronized (L.dirMap) {
                    L.dirMap.remove(mid);
                }
            }
            deleteRecursively(new File(Json.str(task, "path", "")));
            L.releaseTask(mid, false);
            if (L.listener != null) {
                L.listener.onMessageRemoved(mid);
            }
            L.log("已取消文件夹接收任务 " + mid + "（删除未完成目录）");
        } else {
            if (st != null) {
                st.state = CANCELLED;
                st.reason = "已取消";
            }
            if (L.listener != null) {
                L.listener.onMessageRemoved(mid);
            }
            L.log("已取消文件夹发送任务 " + mid + "（已通知对端）");
        }
        return true;
    }

    // ==================== 接收端 ====================

    static final class PullState {
        final String mid;
        final String peer;
        final String name;
        final DirRx dir;
        final List<String> rels = new ArrayList<String>();
        final Map<String, Long> sizeByRel = new HashMap<String, Long>();
        final Map<String, String> shaByRel = new HashMap<String, String>();
        final Set<String> done = new HashSet<String>();
        final Map<String, Integer> attempts = new HashMap<String, Integer>();
        final List<String> failed = new ArrayList<String>();
        final LinkedBlockingQueue<Map<String, Object>> results = new LinkedBlockingQueue<Map<String, Object>>();
        long totalSize = 0L;
        long bytesDone = 0L;
        int lastPct = -1;
        volatile String state = ACTIVE;
        volatile String reason = "";
        Thread thread;

        PullState(String mid, String peer, String name, DirRx dir) {
            this.mid = mid;
            this.peer = peer == null ? "" : peer;
            this.name = name == null ? "folder" : name;
            this.dir = dir;
        }
    }

    /** 接收端收到 dir_manifest：建/复用任务与目录、持久化清单、启动拉取循环 / 或回状态 */
    void onManifest(Session s, Map<String, Object> j) {
        if (L.store == null) {
            return;
        }
        final String mid = Json.str(j, "mid", "");
        final String name = Json.str(j, "name", "folder");
        final int count = Json.integer(j, "fileCount", 0);
        final long total = Json.lng(j, "totalSize", 0L);
        final int skipped = Json.integer(j, "skipped", 0);
        if (mid.isEmpty()) {
            return;
        }
        List<String> rels = strList(j.get("list"));
        List<Long> sizes = longList(j.get("sizes"));
        List<String> shas = strList(j.get("sha"));
        if (rels.isEmpty() && count > 0) {
            L.log("收到文件夹清单但缺少成员列表，忽略本次清单: " + name);
            return;
        }
        // 已有任务的终态/墓碑核对
        Map<String, Object> task = L.store.getDirTask(mid);
        if (task != null) {
            String state = Json.str(task, "state", "");
            String role = Json.str(task, "role", "");
            if (CANCELLED.equals(state) && ROLE_RECV.equals(role)) {
                // 本端此前已取消（可能是离线取消）：告知发送端
                L.trySend(s, Protocol.dirState(mid, CANCELLED, Json.str(task, "reason", "已取消"), false));
                return;
            }
            if (DONE.equals(state) && ROLE_RECV.equals(role)) {
                // 本端此前已收齐：直接宣告完成
                L.trySend(s, Protocol.dirDone(mid, true, new ArrayList<String>(), ""));
                return;
            }
        }
        try {
            if (rels.isEmpty()) {
                // 空目录：直接完成
                L.trySend(s, Protocol.dirDone(mid, true, new ArrayList<String>(), ""));
                return;
            }
            // 已在拉取中（同 mid 重复 manifest）：让当前循环继续，不重复起线程
            PullState live = pulls.get(mid);
            if (live != null && live.state == ACTIVE) {
                L.log("收到重复的文件夹清单 " + name + "（mid=" + mid + "），沿用进行中的拉取任务");
                return;
            }
            // 单任务槽
            if (!L.claimTask(mid, s.remoteIp(), "recv", "文件夹 " + name)) {
                L.log("本机正忙（" + L.busyHolder() + "），回 busy 拒绝接收文件夹 " + name + "（mid=" + mid + "）");
                L.markBusyId(mid);
                L.trySend(s, Protocol.busy(mid, name, L.busyHolder(), "dir"));
                return;
            }
            DirRx dir;
            boolean isNewDir = false;
            boolean createdFolder = false;
            synchronized (L.dirMap) {
                dir = L.dirMap.get(mid);
                if (dir == null) {
                    File folder;
                    if (task != null && !Json.str(task, "path", "").isEmpty()) {
                        folder = new File(Json.str(task, "path", ""));
                    } else {
                        folder = LinkNames.createUniqueDir(L.store.receivedDir().toFile(), LinkNames.sanitizeDir(name));
                    }
                    if (!folder.isDirectory()) {
                        folder.mkdirs();
                        createdFolder = true;
                    }
                    dir = new DirRx(mid, name, s.remoteIp(), count, total, folder, folder.getAbsolutePath());
                    L.dirMap.put(mid, dir);
                    isNewDir = true;
                }
            }
            // 已完成成员（断线续传）：从持久化任务取
            Set<String> prevDone = new HashSet<String>();
            long prevBytes = 0L;
            if (task != null && ROLE_RECV.equals(Json.str(task, "role", ""))) {
                prevDone.addAll(strList(task.get("done")));
                prevBytes = Json.lng(task, "bytesDone", 0L);
            }
            // 已完成成员必须在盘且大小对；不一致则从已完成集合剔除重拉
            Set<String> completed = new HashSet<String>();
            long bytesDone = 0L;
            for (int i = 0; i < rels.size(); i++) {
                String p = rels.get(i);
                long sz = i < sizes.size() ? sizes.get(i).longValue() : -1L;
                if (prevDone.contains(p) && dir.fileFor(p).isFile()
                        && (sz < 0L || dir.fileFor(p).length() == sz)) {
                    completed.add(p);
                    if (sz > 0L) {
                        bytesDone += sz;
                    }
                }
            }
            synchronized (dir) {
                dir.count = count;
                dir.total = total;
                dir.skipped = skipped;
                dir.doneFiles = completed.size();
                dir.doneBytes = bytesDone;
                dir.failed = false;
                dir.lastPct = -1;
                dir.lastActivity = System.currentTimeMillis();
                dir.finished = false;
                dir.got.clear();
                dir.got.addAll(completed);
                dir.bad.clear();
                dir.usedRel.clear();
                dir.expect = new HashSet<String>(rels);
                dir.expectSizes.clear();
                for (int i = 0; i < rels.size(); i++) {
                    dir.expectSizes.put(rels.get(i), Long.valueOf(i < sizes.size() ? sizes.get(i).longValue() : -1L));
                }
                for (String p : completed) {
                    dir.usedRel.add(LinkNames.sanitizeRelPath(p).toLowerCase(java.util.Locale.ROOT));
                }
            }
            PullState ps = new PullState(mid, s.remoteIp(), name, dir);
            ps.totalSize = total;
            ps.bytesDone = bytesDone;
            for (int i = 0; i < rels.size(); i++) {
                String p = rels.get(i);
                ps.rels.add(p);
                ps.sizeByRel.put(p, Long.valueOf(i < sizes.size() ? sizes.get(i).longValue() : -1L));
                ps.shaByRel.put(p, i < shas.size() ? shas.get(i) : "");
                if (completed.contains(p)) {
                    ps.done.add(p);
                }
            }
            // 持久化任务
            Map<String, Object> nt = buildTask(mid, ROLE_RECV, s.remoteIp(), name, dir.desc, rels, sizes, shas,
                    skipped, total);
            nt.put("done", new ArrayList<String>(completed));
            nt.put("bytesDone", Long.valueOf(bytesDone));
            nt.put("pct", Integer.valueOf(ps.totalSize > 0 ? (int) ((bytesDone * 100) / ps.totalSize) : 0));
            if (task != null) {
                nt.put("createdAt", Long.valueOf(Json.lng(task, "createdAt", System.currentTimeMillis())));
            }
            L.store.saveDirTask(nt);
            // 气泡
            Msg m = new Msg();
            m.mid = mid;
            m.peerIp = dir.peerIp;
            m.dir = Msg.DIR_PEER;
            m.kind = Msg.KIND_FILE;
            m.fileName = name;
            m.fileSize = total;
            m.filePath = dir.desc;
            m.progress = ps.totalSize > 0 ? (int) ((bytesDone * 100) / ps.totalSize) : 0;
            m.isDir = true;
            m.dirCount = count;
            m.ts = System.currentTimeMillis();
            m.status = Msg.ST_SENDING;
            L.emit(m);
            L.log("收到文件夹校验清单 " + name + "（" + rels.size() + " 个文件，"
                    + (completed.isEmpty() ? "从头拉取" : "续传：已有 " + completed.size() + " 个") + "）");
            PullState raced = pulls.putIfAbsent(mid, ps);
            if (raced != null) {
                // 并发重复 manifest：已有活跃拉取 → 放弃本次
                L.log("拉取任务已存在（mid=" + mid + "），忽略本次清单启动");
                return;
            }
            ps.lastPct = m.progress;
            startPullThread(ps);
        } catch (Throwable t) {
            L.log("创建清单接收任务失败: " + t);
            L.releaseTask(mid, false);
            L.trySend(s, Protocol.dirState(mid, FAILED, "本端创建接收任务失败", false));
        }
    }

    private void startPullThread(PullState ps) {
        Thread t = new Thread(() -> pullLoop(ps), "pp-dirpull-" + ps.mid);
        t.setDaemon(true);
        ps.thread = t;
        t.start();
    }

    private long memberWaitMs(long size) {
        long perMb = 4000L;
        long extra = size > 0 ? (size / (1024L * 1024L)) * perMb : 0L;
        return MEMBER_WAIT_MIN_MS + extra;
    }

    private boolean sessionAlive(PullState ps) {
        Session s = L.sessionOf(ps.peer);
        if (s != null && !s.closed) {
            return true;
        }
        s = L.sessionByGroup(ps.peer);
        return s != null && !s.closed;
    }

    private void pullLoop(PullState ps) {
        String mid = ps.mid;
        try {
            L.log("开始按清单拉取文件夹 " + ps.name + "（" + ps.rels.size() + " 个文件）");
            while (ps.state == ACTIVE) {
                Session s = L.sessionOf(ps.peer);
                if (s == null || s.closed) {
                    s = L.sessionByGroup(ps.peer);
                }
                if (s == null || s.closed) {
                    L.log("文件夹拉取会话断开，任务保留待续传: " + ps.name + "（已完成 " + ps.done.size()
                            + "/" + ps.rels.size() + "）");
                    return;
                }
                String next = null;
                for (String rel : ps.rels) {
                    if (!ps.done.contains(rel) && !ps.failed.contains(rel)) {
                        next = rel;
                        break;
                    }
                }
                if (next == null) {
                    finishPull(ps, true);
                    return;
                }
                int att = ps.attempts.get(next) == null ? 0 : ps.attempts.get(next).intValue();
                long want = ps.sizeByRel.get(next) == null ? -1L : ps.sizeByRel.get(next).longValue();
                try {
                    L.trySend(s, Protocol.dirPull(mid, next));
                } catch (Throwable t) {
                    L.log("发送 dir_pull 失败: " + t);
                    return;
                }
                long deadline = System.currentTimeMillis() + memberWaitMs(want);
                Map<String, Object> res = null;
                while (ps.state == ACTIVE) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0L) {
                        break;
                    }
                    Map<String, Object> r;
                    try {
                        r = ps.results.poll(Math.min(left, 500L), TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (r == null) {
                        if (!sessionAlive(ps)) {
                            L.log("文件夹拉取会话断开，任务保留待续传: " + ps.name);
                            return;
                        }
                        continue;
                    }
                    if (!next.equals(r.get("p"))) {
                        continue;
                    }
                    res = r;
                    break;
                }
                if (ps.state != ACTIVE) {
                    return;
                }
                boolean ok = res != null && Boolean.TRUE.equals(res.get("ok"));
                if (!ok) {
                    String err = res == null ? "等待成员超时" : String.valueOf(res.get("err"));
                    String desc = res == null ? "" : String.valueOf(res.get("desc"));
                    cleanupBadMember(ps, next, desc);
                    Session cs = L.sessionOf(ps.peer);
                    if (cs == null || cs.closed) {
                        cs = L.sessionByGroup(ps.peer);
                    }
                    if (cs != null) {
                        L.trySend(cs, Protocol.dirFileAck(mid, next, false, err));
                    }
                    att++;
                    ps.attempts.put(next, Integer.valueOf(att));
                    if (att >= MAX_MEMBER_ATTEMPTS) {
                        ps.failed.add(next);
                        L.log("文件夹成员 " + next + " 连续 " + att + " 次校验失败，标记失败: " + err);
                        persistPull(ps);
                    } else {
                        L.log("文件夹成员 " + next + " 校验未通过（" + err + "），第 " + (att + 1) + " 次重拉");
                    }
                    if (res == null && !sessionAlive(ps)) {
                        return;
                    }
                    continue;
                }
                // 成功：记完成、持久化、回执+进度
                ps.done.add(next);
                ps.attempts.remove(next);
                long sz = ps.sizeByRel.get(next) == null ? 0L : ps.sizeByRel.get(next).longValue();
                if (sz > 0L) {
                    ps.bytesDone += sz;
                }
                synchronized (ps.dir) {
                    if (!ps.dir.got.contains(next)) {
                        ps.dir.got.add(next);
                    }
                    ps.dir.lastActivity = System.currentTimeMillis();
                }
                persistPull(ps);
                Session cs = L.sessionOf(ps.peer);
                if (cs == null || cs.closed) {
                    cs = L.sessionByGroup(ps.peer);
                }
                if (cs != null) {
                    L.trySend(cs, Protocol.dirFileAck(mid, next, true, ""));
                    L.trySend(cs, Protocol.dirProgress(mid, ps.done.size(), ps.bytesDone,
                            ps.rels.size(), ps.totalSize));
                }
                int pct = ps.totalSize > 0 ? (int) ((ps.bytesDone * 100) / ps.totalSize)
                        : (ps.done.size() * 100) / Math.max(1, ps.rels.size());
                if (pct > 99 && ps.done.size() < ps.rels.size()) {
                    pct = 99;
                }
                if (pct != ps.lastPct) {
                    ps.lastPct = pct;
                    Msg u = recvBubble(ps);
                    u.progress = pct;
                    u.status = Msg.ST_SENDING;
                    if (L.listener != null) {
                        L.listener.onMessageUpdated(u);
                    }
                }
                L.log("文件夹成员 " + next + " 校验通过（" + ps.done.size() + "/" + ps.rels.size() + "）");
            }
        } catch (Throwable t) {
            L.log("文件夹拉取循环异常 " + ps.name + ": " + t);
            ps.state = FAILED;
            ps.reason = "拉取异常: " + t;
            try {
                persistPull(ps);
            } catch (Throwable ignore) {
            }
        }
    }

    private Msg recvBubble(PullState ps) {
        Msg u = new Msg();
        u.mid = ps.mid;
        u.peerIp = ps.dir.peerIp;
        u.dir = Msg.DIR_PEER;
        u.kind = Msg.KIND_FILE;
        u.fileName = ps.name;
        u.fileSize = ps.totalSize;
        u.filePath = ps.dir.desc;
        u.isDir = true;
        u.dirCount = ps.rels.size();
        return u;
    }

    /** 拉取进度与完成标记持久化 */
    private void persistPull(PullState ps) {
        if (L.store == null) {
            return;
        }
        Map<String, Object> t = L.store.getDirTask(ps.mid);
        if (t == null) {
            return;
        }
        t.put("state", ps.state);
        t.put("reason", ps.reason);
        t.put("done", new ArrayList<String>(ps.done));
        t.put("bytesDone", Long.valueOf(ps.bytesDone));
        int pct = ps.totalSize > 0 ? (int) ((ps.bytesDone * 100) / ps.totalSize) : 0;
        t.put("pct", Integer.valueOf(Math.min(100, pct)));
        if (!ps.failed.isEmpty()) {
            t.put("failed", new ArrayList<String>(ps.failed));
        }
        t.put("updatedAt", Long.valueOf(System.currentTimeMillis()));
        L.store.saveDirTask(t);
    }

    /** 校验失败成员的清理：删掉落盘文件/半成品，清掉目录记账，允许重拉同名成员落回原路径 */
    private void cleanupBadMember(PullState ps, String rel, String desc) {
        try {
            String mm = memberMid(ps.mid, rel);
            if (L.store != null) {
                L.store.removePartial(mm);
                Object po = L.store.getPartial(mm);
                if (po != null) {
                    deleteRecursively(new File(Json.str((Map<String, Object>) po, "path", "")));
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            if (desc != null && !desc.isEmpty()) {
                File f = new File(desc);
                if (f.exists() && f.isFile()) {
                    f.delete();
                }
            }
        } catch (Throwable ignore) {
        }
        synchronized (ps.dir) {
            ps.dir.got.remove(rel);
            ps.dir.bad.remove(rel);
            ps.dir.usedRel.remove(LinkNames.sanitizeRelPath(rel).toLowerCase(java.util.Locale.ROOT));
            ps.dir.finished = false;
        }
    }

    /** 清单拉取全部结束：落完成标记、回 dir_done、更新气泡、放槽 */
    private void finishPull(PullState ps, boolean allAttempted) {
        boolean allOk = ps.failed.isEmpty();
        ps.state = allOk ? DONE : FAILED;
        ps.reason = allOk ? "" : "部分成员校验失败";
        pulls.remove(ps.mid, ps);
        persistPull(ps);
        Session cs = L.sessionOf(ps.peer);
        if (cs == null || cs.closed) {
            cs = L.sessionByGroup(ps.peer);
        }
        if (cs != null) {
            L.trySend(cs, Protocol.dirProgress(ps.mid, ps.rels.size(), ps.bytesDone,
                    ps.rels.size(), ps.totalSize));
            L.trySend(cs, Protocol.dirDone(ps.mid, allOk, ps.failed, ps.reason));
        }
        synchronized (ps.dir) {
            ps.dir.finished = true;
            ps.dir.finishedAt = System.currentTimeMillis();
            ps.dir.failed = !allOk;
            ps.dir.doneFiles = ps.done.size();
            ps.dir.doneBytes = ps.bytesDone;
        }
        Msg u = recvBubble(ps);
        if (allOk) {
            u.progress = 100;
            u.status = Msg.ST_OK;
            Speeds.end(ps.mid);
        } else {
            int pct = ps.totalSize > 0 ? (int) ((ps.bytesDone * 100) / ps.totalSize) : 0;
            u.progress = Math.min(99, pct);
            u.status = Msg.ST_FAILED;
            StringBuilder sb = new StringBuilder("以下成员校验失败: ");
            for (int i = 0; i < Math.min(5, ps.failed.size()); i++) {
                if (i > 0) {
                    sb.append("，");
                }
                sb.append(ps.failed.get(i));
            }
            if (ps.failed.size() > 5) {
                sb.append(" 等 ").append(ps.failed.size()).append(" 个");
            }
            u.text = sb.toString();
        }
        if (L.listener != null) {
            L.listener.onMessageUpdated(u);
        }
        L.releaseTask(ps.mid, true);
        if (allOk) {
            L.log("文件夹接收完成 " + ps.name + "（" + ps.rels.size() + " 个文件，全部 SHA-256 校验通过）");
        } else {
            L.log("文件夹接收不完整 " + ps.name + "：完成 " + ps.done.size() + "/" + ps.rels.size()
                    + "，失败 " + ps.failed.size() + " → " + u.text);
        }
    }

    /** 成员落盘结束（file_done 收尾后调用）：SHA-256 校验并投递给拉取循环 */
    void onMemberDone(Session s, Object rxObj, boolean ioOk) {
        final LinkReceive.Rx rx = (LinkReceive.Rx) rxObj;
        PullState ps = pulls.get(rx.dirId);
        if (ps == null) {
            return; // 旧推送流程（非 dp）
        }
        String p = rx.relPath;
        boolean ok = ioOk;
        String err = "";
        String desc = rx.desc;
        if (ok) {
            File landed = desc == null ? null : new File(desc);
            if (landed == null || !landed.isFile()) {
                ok = false;
                err = "落盘文件不存在";
            } else if (rx.size >= 0L && landed.length() != rx.size) {
                ok = false;
                err = "落盘大小不符";
            } else {
                String want = ps.shaByRel.get(p);
                if (want != null && !want.isEmpty()) {
                    try {
                        String got = sha256Hex(landed);
                        if (!want.equalsIgnoreCase(got)) {
                            ok = false;
                            err = "SHA-256 校验不一致";
                        }
                    } catch (Throwable t) {
                        ok = false;
                        err = "校验失败: " + t;
                    }
                }
            }
        } else {
            err = "落盘/字节数未过";
        }
        Map<String, Object> res = new HashMap<String, Object>();
        res.put("p", p);
        res.put("ok", Boolean.valueOf(ok));
        res.put("err", err);
        res.put("desc", desc == null ? "" : desc);
        ps.results.offer(res);
        L.log("清单成员接收 " + p + " → " + (ok ? "SHA-256 校验通过" : "失败（" + err + "）"));
    }

    /** 会话就绪（握手/配对完成）：恢复持久化的 dp 目录任务（接收端续拉、发送端续供/重发墓碑） */
    void onSessionReady(Session s) {
        if (L.store == null || s == null) {
            return;
        }
        List<Map<String, Object>> tasks = L.store.loadDirTasks();
        for (Map<String, Object> t : tasks) {
            String mid = Json.str(t, "mid", "");
            String peer = Json.str(t, "peer", "");
            String role = Json.str(t, "role", "");
            String state = Json.str(t, "state", "");
            Session ts = L.sessionByGroup(peer);
            if (ts != s) {
                continue;
            }
            if (ROLE_RECV.equals(role)) {
                if (CANCELLED.equals(state) || DONE.equals(state) || FAILED.equals(state)) {
                    continue;
                }
                if (pulls.get(mid) != null) {
                    continue;
                }
                try {
                    resumeRecvTask(t);
                } catch (Throwable e) {
                    L.log("恢复文件夹拉取任务失败 " + mid + ": " + e);
                }
            } else if (ROLE_SEND.equals(role)) {
                if (CANCELLED.equals(state)) {
                    if (!Json.bool(t, "cancelledAcked", false)) {
                        L.trySend(s, Protocol.dirState(mid, CANCELLED, Json.str(t, "reason", "已取消"), false));
                    }
                    continue;
                }
                if (ACTIVE.equals(state)) {
                    resumeSendTask(t);
                }
            }
        }
    }

    /** 重启/重连后恢复接收端拉取（DirRx 可能已不在内存） */
    private void resumeRecvTask(Map<String, Object> task) {
        String mid = Json.str(task, "mid", "");
        String name = Json.str(task, "name", "folder");
        String peer = Json.str(task, "peer", "");
        String path = Json.str(task, "path", "");
        List<Map<String, Object>> items = parseItems(task);
        if (items.isEmpty()) {
            return;
        }
        if (!L.claimTask(mid, peer, "recv", "文件夹 " + name)) {
            return;
        }
        File folder = new File(path);
        folder.mkdirs();
        DirRx dir;
        synchronized (L.dirMap) {
            dir = L.dirMap.get(mid);
            if (dir == null) {
                dir = new DirRx(mid, name, peer, items.size(), Json.lng(task, "totalSize", 0L),
                        folder, folder.getAbsolutePath());
                L.dirMap.put(mid, dir);
            }
        }
        List<String> rels = new ArrayList<String>();
        List<Long> sizes = new ArrayList<Long>();
        List<String> shas = new ArrayList<String>();
        for (Map<String, Object> it : items) {
            rels.add(Json.str(it, "p", ""));
            sizes.add(Long.valueOf(Json.lng(it, "s", -1L)));
            shas.add(Json.str(it, "h", ""));
        }
        PullState ps = new PullState(mid, peer, name, dir);
        ps.totalSize = Json.lng(task, "totalSize", 0L);
        Set<String> prevDone = new HashSet<String>(strList(task.get("done")));
        long bytesDone = 0L;
        Set<String> completed = new HashSet<String>();
        for (int i = 0; i < rels.size(); i++) {
            String p = rels.get(i);
            long sz = sizes.get(i).longValue();
            ps.rels.add(p);
            ps.sizeByRel.put(p, Long.valueOf(sz));
            ps.shaByRel.put(p, shas.get(i));
            if (prevDone.contains(p) && dir.fileFor(p).isFile()
                    && (sz < 0L || dir.fileFor(p).length() == sz)) {
                completed.add(p);
                ps.done.add(p);
                if (sz > 0L) {
                    bytesDone += sz;
                }
            }
        }
        ps.bytesDone = bytesDone;
        synchronized (dir) {
            dir.count = items.size();
            dir.total = ps.totalSize;
            dir.doneFiles = completed.size();
            dir.doneBytes = bytesDone;
            dir.failed = false;
            dir.finished = false;
            dir.lastActivity = System.currentTimeMillis();
            dir.got.clear();
            dir.got.addAll(completed);
            dir.bad.clear();
            dir.usedRel.clear();
            dir.expect = new HashSet<String>(rels);
            dir.expectSizes.clear();
            for (int i = 0; i < rels.size(); i++) {
                dir.expectSizes.put(rels.get(i), sizes.get(i));
            }
            for (String p : completed) {
                dir.usedRel.add(LinkNames.sanitizeRelPath(p).toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (pulls.putIfAbsent(mid, ps) != null) {
            return;
        }
        Msg m = new Msg();
        m.mid = mid;
        m.peerIp = peer;
        m.dir = Msg.DIR_PEER;
        m.kind = Msg.KIND_FILE;
        m.fileName = name;
        m.fileSize = ps.totalSize;
        m.filePath = dir.desc;
        m.progress = ps.totalSize > 0 ? (int) ((bytesDone * 100) / ps.totalSize) : 0;
        m.isDir = true;
        m.dirCount = rels.size();
        m.status = Msg.ST_SENDING;
        m.ts = System.currentTimeMillis();
        L.emit(m);
        ps.lastPct = m.progress;
        L.log("恢复文件夹拉取任务 " + name + "：已完成 " + completed.size() + "/" + rels.size());
        startPullThread(ps);
    }

    /** 发送端恢复供应（重连/重启/收到 dir_pull 但 serve 未起）：重新排进发送串行队列续供清单 */
    void resumeSendTask(Map<String, Object> task) {
        if (task == null || L.store == null) {
            return;
        }
        String mid = Json.str(task, "mid", "");
        String peer = Json.str(task, "peer", "");
        String path = Json.str(task, "path", "");
        if (mid.isEmpty() || !ACTIVE.equals(Json.str(task, "state", ""))) {
            return;
        }
        ServeState cur = serves.get(mid);
        if (cur != null && cur.state == ACTIVE) {
            return;
        }
        if (L.inFlight.contains(mid) || L.isCanceled(mid, null)) {
            return;
        }
        if (!L.resendQueued.add(mid)) {
            return;
        }
        File dir = new File(path);
        if (!dir.isDirectory()) {
            autoCancelSendTask(mid, task, "源目录已不存在: " + path, null, null);
            L.resendQueued.remove(mid);
            return;
        }
        // 优先用待发队列里的原气泡记录（保留文件数等展示信息）
        Msg item = null;
        for (Msg pm : L.store.loadPending()) {
            if (mid.equals(pm.mid)) {
                item = pm;
                break;
            }
        }
        if (item == null) {
            item = new Msg();
            item.mid = mid;
            item.peerIp = peer;
            item.dir = Msg.DIR_SELF;
            item.kind = Msg.KIND_FILE;
            item.fileName = Json.str(task, "name", "folder");
            item.fileSize = Json.lng(task, "totalSize", 0L);
            item.filePath = path;
            item.isDir = true;
            item.dirCount = Json.integer(task, "fileCount", 0);
            item.progress = Json.integer(task, "pct", 0);
            item.status = Msg.ST_PENDING;
        }
        // 源文件核对：缺了就自动取消（断线期间被删）
        List<File> files = new ArrayList<File>();
        for (Map<String, Object> it : parseItems(task)) {
            String p = Json.str(it, "p", "");
            long sz = Json.lng(it, "s", -1L);
            File f = new File(dir, p);
            if (!f.isFile() || (sz >= 0L && f.length() != sz)) {
                autoCancelSendTask(mid, task, "源文件已被删除或已变动: " + p, null, item);
                L.resendQueued.remove(mid);
                return;
            }
            files.add(f);
        }
        if (files.isEmpty()) {
            autoCancelSendTask(mid, task, "源目录内没有文件", null, item);
            L.resendQueued.remove(mid);
            return;
        }
        final Msg fit = item;
        final File fdir = dir;
        final List<File> ffiles = files;
        final int fskipped = Json.integer(task, "skipped", 0);
        final String fpeer = peer;
        L.enqueueFileSend("继续发送文件夹 " + fit.fileName, () -> {
            try {
                if (L.isCanceled(mid, null) || !L.store.hasPending(mid)) {
                    return;
                }
                int r = L.consent.ensureDataConsent(fpeer, mid, DataConsent.KIND_FILE,
                        "发送文件夹", fit.fileName, fit.fileSize);
                if (r != DataConsent.OK) {
                    return;
                }
                fit.status = Msg.ST_SENDING;
                L.send.doSendFolder(fdir, fit, ffiles, new ArrayList<String>(), fskipped);
            } finally {
                L.resendQueued.remove(mid);
            }
        });
    }
}