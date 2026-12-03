package com.supermanh.lanlink

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object LanLinkProto {
    const val PROTO = 4
    const val VERSION = "2.2"
    const val PORT = 50505
    const val DISC_PORT = 50506
    const val RELAY_PORT = 50507
    val DISC_MSG = "LANLINK_DISCOVER_V2".toByteArray(Charsets.UTF_8)
    const val CHUNK = 4 * 1024 * 1024
    const val SOCK_RCV_BUF = 8 * 1024 * 1024
    const val SOCK_SND_BUF = 4 * 1024 * 1024

    private val rng = SecureRandom()

    fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return b.toHex()
    }

    fun ByteArray.toHex(): String {
        val out = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun String.hexToBytes(): ByteArray {
        val s = trim()
        if (s.isEmpty() || s.length % 2 != 0) return ByteArray(0)
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return ByteArray(0)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun pwKey(pw: String): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("lanlink-v4-pw".toByteArray(Charsets.UTF_8))
        md.update(pw.toByteArray(Charsets.UTF_8))
        return md.digest()
    }

    fun calcMac(pw: String, prefix: Byte, tr: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pwKey(pw), "HmacSHA256"))
        mac.update(prefix)
        mac.update(tr)
        return mac.doFinal().toHex()
    }

    fun relayMac(key: String, nonce: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update("lanlink-relay".toByteArray(Charsets.UTF_8))
        mac.update(nonce)
        return mac.doFinal().toHex()
    }

    fun isRelayHost(h: String): Boolean = h.startsWith("#")

    fun fmtId(id: String): String {
        val d = id.replace(Regex("\\D"), "")
        return d.chunked(3).joinToString(" ")
    }

    fun parseAddr(text: String, defaultPort: Int = PORT): Pair<String, Int> {
        val t = text.trim().replace('\u00A0', ' ')
        val digits = t.replace(Regex("[\\s\\-.]"), "")
        if (Regex("#?\\d{9}").matches(digits)) {
            return Pair("#" + digits.trimStart('#'), defaultPort)
        }
        val ipv6 = Regex("\\[([^\\]]+)](?::(\\d+))?").matchEntire(t)
        if (ipv6 != null) {
            val p = ipv6.groupValues[2].toIntOrNull() ?: defaultPort
            return Pair(ipv6.groupValues[1], p)
        }
        if (t.count { it == ':' } == 1) {
            val idx = t.lastIndexOf(':')
            val h = t.substring(0, idx).trim()
            val p = t.substring(idx + 1).trim().toIntOrNull() ?: defaultPort
            return Pair(h, p)
        }
        return Pair(t, defaultPort)
    }

    fun tuneSocket(s: Socket) {
        try { s.tcpNoDelay = true } catch (_: Exception) {}
        try { s.keepAlive = true } catch (_: Exception) {}
        try { s.receiveBufferSize = SOCK_RCV_BUF } catch (_: Exception) {}
        try { s.sendBufferSize = SOCK_SND_BUF } catch (_: Exception) {}
    }

    fun sendMsg(out: OutputStream, obj: JSONObject, payload: ByteArray? = null) {
        val h = obj.toString().toByteArray(Charsets.UTF_8)
        val plen = payload?.size ?: 0
        val hdr = ByteBuffer.allocate(8 + h.size).order(ByteOrder.BIG_ENDIAN)
        hdr.putInt(h.size)
        hdr.putInt(plen)
        hdr.put(h)
        synchronized(out) {
            out.write(hdr.array())
            if (payload != null && plen > 0) {
                out.write(payload)
            }
            out.flush()
        }
    }

    /**
     * Đường gửi siêu tốc không tạo rác bộ nhớ (Zero-GC) cho chuột 1000Hz, con lăn & phím cơ gắn ngoài.
     */
    fun sendRawJson(out: OutputStream, asciiJson: String, scratch: ByteArray) {
        val len = asciiJson.length
        val buf = if (scratch.size >= 8 + len) scratch else ByteArray(8 + len)
        buf[0] = ((len ushr 24) and 0xFF).toByte()
        buf[1] = ((len ushr 16) and 0xFF).toByte()
        buf[2] = ((len ushr 8) and 0xFF).toByte()
        buf[3] = (len and 0xFF).toByte()
        buf[4] = 0; buf[5] = 0; buf[6] = 0; buf[7] = 0
        for (i in 0 until len) {
            buf[8 + i] = asciiJson[i].code.toByte()
        }
        synchronized(out) {
            out.write(buf, 0, 8 + len)
            out.flush()
        }
    }

    fun recvExact(inp: InputStream, n: Int, reuseBuf: ByteArray? = null): ByteArray {
        if (n <= 0) return ByteArray(0)
        val buf = if (reuseBuf != null && reuseBuf.size >= n) reuseBuf else ByteArray(n)
        var got = 0
        while (got < n) {
            val k = inp.read(buf, got, n - got)
            if (k <= 0) throw EOFException("Mất kết nối")
            got += k
        }
        return buf
    }

    data class WireMsg(val header: JSONObject, val payload: ByteArray, val payloadLen: Int)

    fun recvMsg(
        inp: InputStream,
        hdrBuf8: ByteArray = ByteArray(8),
        payloadBuf: ByteArray? = null,
        hdrJsonBuf: ByteArray? = null
    ): WireMsg {
        recvExact(inp, 8, hdrBuf8)
        val bb = ByteBuffer.wrap(hdrBuf8).order(ByteOrder.BIG_ENDIAN)
        val hl = bb.int
        val pl = bb.int
        if (hl < 0 || hl > 64 * 1024 * 1024 || pl < 0 || pl > 256 * 1024 * 1024) {
            throw IllegalStateException("Gói tin không hợp lệ")
        }
        val hb = recvExact(inp, hl, hdrJsonBuf)
        val j = JSONObject(String(hb, 0, hl, Charsets.UTF_8))
        val pb = if (pl > 0) recvExact(inp, pl, payloadBuf) else ByteArray(0)
        return WireMsg(j, pb, pl)
    }

    fun openConn(host: String, port: Int, relayAddr: String, relayKey: String, timeoutMs: Int = 7000): Socket {
        if (isRelayHost(host)) {
            if (relayAddr.isBlank()) throw IllegalArgumentException("Chưa nhập Máy chủ trung gian trong ⚙ Cài đặt")
            val (rh, rp) = parseAddr(relayAddr, RELAY_PORT)
            val s = Socket()
            tuneSocket(s)
            s.connect(InetSocketAddress(rh, rp), maxOf(timeoutMs, 10000))
            try {
                s.soTimeout = 12000
                val inp = s.getInputStream()
                val out = s.getOutputStream()
                val hello = recvMsg(inp).header
                if (hello.optString("app") != "lanlink-relay") {
                    throw IllegalStateException("$rh:$rp không phải máy chủ trung gian LAN Link")
                }
                val nonce = hello.optString("nonce").hexToBytes()
                val req = JSONObject().apply {
                    put("op", "conn")
                    put("id", host.removePrefix("#"))
                    put("auth", if (relayKey.isNotEmpty()) relayMac(relayKey, nonce) else "")
                }
                sendMsg(out, req)
                val r = recvMsg(inp).header
                if (!r.optBoolean("ok")) {
                    throw IllegalStateException(r.optString("err", "Máy chủ trung gian từ chối"))
                }
                return s
            } catch (e: Exception) {
                try { s.close() } catch (_: Exception) {}
                throw e
            }
        }
        val s = Socket()
        tuneSocket(s)
        s.connect(InetSocketAddress(host, port), timeoutMs)
        return s
    }

    data class DiscoveredHost(
        val ip: String,
        val name: String,
        val port: Int,
        val pingMs: Int,
        val ver: String
    )

    fun localIpv4(): String {
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return ""
            for (ni in en) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        return a.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    fun broadcastTargets(): Set<InetAddress> {
        val set = LinkedHashSet<InetAddress>()
        try { set.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            if (en != null) {
                for (ni in en) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        val b = ia.broadcast
                        if (b is Inet4Address) set.add(b)
                    }
                }
            }
        } catch (_: Exception) {}
        return set
    }

    fun discoverLan(
        timeoutMs: Int = 650,
        knownIps: Collection<String> = emptyList(),
        onFastHit: ((DiscoveredHost) -> Unit)? = null
    ): List<DiscoveredHost> {
        val found = LinkedHashMap<String, DiscoveredHost>()
        val selfIp = localIpv4()
        val sock = DatagramSocket()
        try {
            sock.broadcast = true
            sock.soTimeout = 110
            val targets = LinkedHashSet<InetAddress>()
            // Ưu tiên bắn thẳng Unicast tới các IP đã từng kết nối -> phản hồi < 3ms kể cả khi Router chặn Broadcast!
            for (kip in knownIps) {
                if (kip.isNotBlank() && !kip.startsWith("#") && kip != selfIp) {
                    try { targets.add(InetAddress.getByName(kip)) } catch (_: Exception) {}
                }
            }
            targets.addAll(broadcastTargets())
            for (round in 0 until 2) {
                val tSend = System.nanoTime()
                for (dst in targets) {
                    try {
                        sock.send(DatagramPacket(DISC_MSG, DISC_MSG.size, dst, DISC_PORT))
                    } catch (_: Exception) {}
                }
                val sliceMs = if (round == 0) (timeoutMs * 0.45).toLong().coerceAtLeast(140L) else (timeoutMs * 0.55).toLong().coerceAtLeast(160L)
                val deadline = System.currentTimeMillis() + sliceMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val ip = pkt.address?.hostAddress ?: continue
                        if (ip.startsWith("127.") || (selfIp.isNotEmpty() && ip == selfIp)) continue
                        val j = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                        if (j.optString("app") == "lanlink") {
                            val rtt = ((System.nanoTime() - tSend) / 1_000_000L).toInt().coerceAtLeast(1)
                            val old = found[ip]
                            val bestPing = if (old != null) minOf(rtt, old.pingMs) else rtt
                            val dh = DiscoveredHost(
                                ip = ip,
                                name = j.optString("name", ip),
                                port = j.optInt("port", PORT),
                                pingMs = bestPing,
                                ver = j.optString("ver", "")
                            )
                            val isNew = (old == null)
                            found[ip] = dh
                            if (isNew) onFastHit?.invoke(dh)
                        }
                    } catch (_: Exception) {
                        // timeout slice
                    }
                }
                // Nếu tất cả máy đã lưu đều đã lên đèn xanh ngay vòng 1 -> kết thúc sớm không chờ hết timeout!
                if (round == 0 && knownIps.isNotEmpty() && knownIps.all { it.startsWith("#") || found.containsKey(it) }) {
                    break
                }
            }
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
        return found.values.sortedBy { it.ip }
    }

    fun wakeOnLan(macStr: String) {
        val hex = macStr.replace(Regex("[^0-9a-fA-F]"), "")
        require(hex.length == 12) { "Địa chỉ MAC không hợp lệ" }
        val raw = hex.hexToBytes()
        val pkt = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(raw, 0, pkt, 6 + i * 6, 6)
        val sock = DatagramSocket()
        try {
            sock.broadcast = true
            for (dst in broadcastTargets()) {
                for (p in intArrayOf(9, 7)) {
                    try { sock.send(DatagramPacket(pkt, pkt.size, dst, p)) } catch (_: Exception) {}
                }
            }
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    fun fmtSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        var v = bytes.toDouble()
        for (u in arrayOf("KB", "MB", "GB", "TB")) {
            v /= 1024.0
            if (v < 1024.0 || u == "TB") return String.format("%.1f %s", v, u)
        }
        return "$bytes B"
    }
}

class AuthException(msg: String) : Exception(msg)

class LanClient(
    val host: String,
    val port: Int,
    var password: String,
    val myName: String,
    val relayAddr: String = "",
    val relayKey: String = ""
) {
    var sock: Socket? = null
    lateinit var inp: InputStream
    lateinit var out: OutputStream
    var remoteName: String = host
    var nopass: Boolean = false

    fun connect(timeoutMs: Int = 7000): LanClient {
        val s = LanLinkProto.openConn(host, port, relayAddr, relayKey, timeoutMs)
        try {
            s.soTimeout = 15000
            LanLinkProto.tuneSocket(s)
            inp = BufferedInputStream(s.getInputStream(), 256 * 1024)
            out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            val hello = LanLinkProto.recvMsg(inp).header
            if (hello.optString("app") != "lanlink") {
                throw IllegalStateException("Không phải máy chạy LAN Link")
            }
            if (hello.optInt("proto", 1) != LanLinkProto.PROTO) {
                throw IllegalStateException("Khác phiên bản giao thức (cần LAN Link 2.2 trên máy tính)")
            }
            nopass = hello.optBoolean("nopass", false)
            val usePw = if (nopass) "" else password
            val ns = with(LanLinkProto) { hello.optString("nonce").hexToBytes() }
            val spub = with(LanLinkProto) { hello.optString("pub").hexToBytes() }
            val ncHex = LanLinkProto.randomHex(16)
            val nc = with(LanLinkProto) { ncHex.hexToBytes() }
            val tr = ByteArray(ns.size + nc.size + spub.size)
            System.arraycopy(ns, 0, tr, 0, ns.size)
            System.arraycopy(nc, 0, tr, ns.size, nc.size)
            System.arraycopy(spub, 0, tr, ns.size + nc.size, spub.size)

            val resp = JSONObject().apply {
                put("name", myName)
                put("nonce", ncHex)
                put("pub", "")
                put("auth", LanLinkProto.calcMac(usePw, 'C'.code.toByte(), tr))
            }
            LanLinkProto.sendMsg(out, resp)
            val r = LanLinkProto.recvMsg(inp).header
            if (!r.optBoolean("ok")) {
                val err = r.optString("err", "Từ chối kết nối")
                if (err.contains("mật khẩu", ignoreCase = true)) throw AuthException(err)
                throw IllegalStateException(err)
            }
            val expectProof = LanLinkProto.calcMac(usePw, 'S'.code.toByte(), tr)
            if (!MessageDigest.isEqual(
                    r.optString("proof").toByteArray(Charsets.UTF_8),
                    expectProof.toByteArray(Charsets.UTF_8)
                )
            ) {
                throw AuthException("Xác thực máy chủ thất bại")
            }
            remoteName = r.optString("name", host)
            s.soTimeout = 0
            sock = s
            return this
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    @Synchronized
    fun request(op: String, params: (JSONObject.() -> Unit)? = null): JSONObject {
        val j = JSONObject().put("op", op)
        params?.invoke(j)
        LanLinkProto.sendMsg(out, j)
        val r = LanLinkProto.recvMsg(inp).header
        if (!r.optBoolean("ok")) {
            throw IllegalStateException(r.optString("err", "Lỗi máy kia"))
        }
        return r
    }

    @Synchronized
    fun downloadToFile(remotePath: String, dstFile: File, expectSize: Long, onProgress: ((Long, Long) -> Unit)? = null) {
        dstFile.parentFile?.mkdirs()
        val req = JSONObject().apply {
            put("op", "get")
            put("path", remotePath)
            put("offset", 0)
            put("expect_size", expectSize)
        }
        LanLinkProto.sendMsg(out, req)
        val r = LanLinkProto.recvMsg(inp).header
        if (!r.optBoolean("ok")) throw IllegalStateException(r.optString("err", "Lỗi tải file"))
        val total = r.optLong("size", expectSize)
        var left = total - r.optLong("offset", 0L)
        val buf = ByteArray(minOf(LanLinkProto.CHUNK.toLong(), maxOf(65536L, left)).toInt())
        var done = 0L
        BufferedOutputStream(FileOutputStream(dstFile), 512 * 1024).use { fos ->
            while (left > 0) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val k = inp.read(buf, 0, want)
                if (k <= 0) throw EOFException("Mất kết nối khi tải file")
                fos.write(buf, 0, k)
                left -= k
                done += k
                onProgress?.invoke(done, total)
            }
            fos.flush()
        }
    }

    @Synchronized
    fun uploadStream(srcStream: InputStream, size: Long, mtimeSec: Double, remotePath: String, onProgress: ((Long, Long) -> Unit)? = null) {
        val req = JSONObject().apply {
            put("op", "put")
            put("path", remotePath)
            put("size", size)
            put("mtime", mtimeSec)
            put("mode", "over")
        }
        LanLinkProto.sendMsg(out, req)
        val r = LanLinkProto.recvMsg(inp).header
        if (!r.optBoolean("ok")) throw IllegalStateException(r.optString("err", "Lỗi gửi file"))
        if (r.optBoolean("skip")) {
            onProgress?.invoke(size, size)
            return
        }
        val off = r.optLong("offset", 0L)
        if (off > 0) {
            var skipLeft = off
            while (skipLeft > 0) {
                val sk = srcStream.skip(skipLeft)
                if (sk <= 0) break
                skipLeft -= sk
            }
        }
        var left = size - off
        var done = off
        val buf = ByteArray(minOf(LanLinkProto.CHUNK.toLong(), maxOf(65536L, left)).toInt())
        while (left > 0) {
            val want = minOf(buf.size.toLong(), left).toInt()
            val k = srcStream.read(buf, 0, want)
            if (k <= 0) throw EOFException("Không đọc được file nguồn")
            out.write(buf, 0, k)
            left -= k
            done += k
            onProgress?.invoke(done, size)
        }
        out.flush()
        val fin = LanLinkProto.recvMsg(inp).header
        if (!fin.optBoolean("ok")) throw IllegalStateException(fin.optString("err", "Lỗi lưu file"))
    }

    fun close() {
        try { sock?.close() } catch (_: Exception) {}
        sock = null
    }
}

data class SavedHost(
    val host: String,
    var name: String,
    var port: Int = LanLinkProto.PORT,
    var password: String = "",
    var mac: String = "",
    var sep: String = "\\",
    var lastUsed: Long = 0L
)

class AppPrefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("lanlink_prefs", Context.MODE_PRIVATE)

    var myName: String
        get() = sp.getString("my_name", Build.MODEL ?: "Android") ?: "Android"
        set(v) = sp.edit().putString("my_name", v).apply()

    var relayAddr: String
        get() = sp.getString("relay_addr", "") ?: ""
        set(v) = sp.edit().putString("relay_addr", v.trim()).apply()

    var relayKey: String
        get() = sp.getString("relay_key", "") ?: ""
        set(v) = sp.edit().putString("relay_key", v).apply()

    var isTouchpad: Boolean
        get() = sp.getBoolean("is_touchpad", false)
        set(v) = sp.edit().putBoolean("is_touchpad", v).apply()

    var mouseSpeed: Float
        get() = sp.getFloat("mouse_speed", 1.8f)
        set(v) = sp.edit().putFloat("mouse_speed", v.coerceIn(0.4f, 4.0f)).apply()

    var hwMouseSpeed: Float
        get() = sp.getFloat("hw_mouse_speed", 1.3f)
        set(v) = sp.edit().putFloat("hw_mouse_speed", v.coerceIn(0.3f, 3.5f)).apply()

    var hwMouseAccel: Boolean
        get() = sp.getBoolean("hw_mouse_accel", true)
        set(v) = sp.edit().putBoolean("hw_mouse_accel", v).apply()

    var scrollSpeed: Float
        get() = sp.getFloat("scroll_speed", 1.25f)
        set(v) = sp.edit().putFloat("scroll_speed", v.coerceIn(0.4f, 3.5f)).apply()

    var showScrollPad: Boolean
        get() = sp.getBoolean("show_scroll_pad", true)
        set(v) = sp.edit().putBoolean("show_scroll_pad", v).apply()

    var isolatePeripherals: Boolean
        get() = sp.getBoolean("isolate_peripherals", true)
        set(v) = sp.edit().putBoolean("isolate_peripherals", v).apply()

    var autoIme: Boolean
        get() = sp.getBoolean("auto_ime", true)
        set(v) = sp.edit().putBoolean("auto_ime", v).apply()

    var presetIdx: Int
        get() = sp.getInt("preset_idx", 0) // 0 = Siêu nét 1Gbps 60fps
        set(v) = sp.edit().putInt("preset_idx", v).apply()

    // Tùy chọn chia đôi 2 máy cùng lúc tối ưu cho màn hình lớn 12.7"
    var splitVertical: Boolean
        get() = sp.getBoolean("split_vertical", false) // false = Trái | Phải, true = Trên / Dưới
        set(v) = sp.edit().putBoolean("split_vertical", v).apply()

    var splitRatio: Float
        get() = sp.getFloat("split_ratio", 0.5f).coerceIn(0.25f, 0.75f)
        set(v) = sp.edit().putFloat("split_ratio", v.coerceIn(0.25f, 0.75f)).apply()

    var edgeCrossMouse: Boolean
        get() = sp.getBoolean("edge_cross_mouse", true)
        set(v) = sp.edit().putBoolean("edge_cross_mouse", v).apply()

    fun setLastDualPair(host1: String, host2: String) {
        if (host1.isBlank() || host2.isBlank() || host1 == host2) return
        sp.edit().putString("last_dual_h1", host1).putString("last_dual_h2", host2).apply()
    }

    fun getLastDualPair(): Pair<String, String>? {
        val h1 = sp.getString("last_dual_h1", "") ?: ""
        val h2 = sp.getString("last_dual_h2", "") ?: ""
        return if (h1.isNotBlank() && h2.isNotBlank() && h1 != h2) Pair(h1, h2) else null
    }

    fun getHosts(): MutableMap<String, SavedHost> {
        val map = LinkedHashMap<String, SavedHost>()
        val raw = sp.getString("hosts_json", "{}") ?: "{}"
        try {
            val j = JSONObject(raw)
            val keys = j.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = j.optJSONObject(k) ?: continue
                map[k] = SavedHost(
                    host = k,
                    name = o.optString("name", k),
                    port = o.optInt("port", LanLinkProto.PORT),
                    password = o.optString("password", ""),
                    mac = o.optString("mac", ""),
                    sep = o.optString("sep", "\\"),
                    lastUsed = o.optLong("last_used", 0L)
                )
            }
        } catch (_: Exception) {}
        return map
    }

    fun saveHosts(map: Map<String, SavedHost>) {
        val j = JSONObject()
        for ((k, h) in map) {
            j.put(k, JSONObject().apply {
                put("name", h.name)
                put("port", h.port)
                put("password", h.password)
                put("mac", h.mac)
                put("sep", h.sep)
                put("last_used", h.lastUsed)
            })
        }
        sp.edit().putString("hosts_json", j.toString()).apply()
    }

    fun upsertHost(h: SavedHost) {
        val m = getHosts()
        val old = m[h.host]
        if (old != null) {
            if (h.password.isEmpty()) h.password = old.password
            if (h.mac.isEmpty()) h.mac = old.mac
            if (h.sep == "\\" && old.sep != "\\") h.sep = old.sep
            if (h.lastUsed == 0L) h.lastUsed = old.lastUsed
        }
        m[h.host] = h
        saveHosts(m)
    }

    fun removeHost(host: String) {
        val m = getHosts()
        m.remove(host)
        saveHosts(m)
    }
}
