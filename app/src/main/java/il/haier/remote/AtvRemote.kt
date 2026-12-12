package il.haier.remote

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/** כתיבה/קריאה מינימלית של protobuf – בלי ספריות חיצוניות. */
object Pb {
    fun varint(value: Long): ByteArray {
        val o = ByteArrayOutputStream()
        var v = value
        while (true) {
            if (v < 0x80L) {
                o.write(v.toInt())
                break
            }
            o.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        return o.toByteArray()
    }

    fun int(n: Int, v: Long): ByteArray = varint((n shl 3).toLong()) + varint(v)
    fun int(n: Int, v: Int): ByteArray = int(n, v.toLong())
    fun bytes(n: Int, b: ByteArray): ByteArray =
        varint(((n shl 3) or 2).toLong()) + varint(b.size.toLong()) + b

    fun str(n: Int, s: String): ByteArray = bytes(n, s.toByteArray(Charsets.UTF_8))

    /** מחזיר: שדה -> רשימת ערכים (Long עבור varint, ByteArray עבור שדות באורך). */
    fun parse(b: ByteArray): Map<Int, List<Any>> {
        val m = HashMap<Int, MutableList<Any>>()
        var i = 0
        fun rv(): Long {
            var r = 0L
            var s = 0
            while (true) {
                val x = b[i++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl s)
                if ((x and 0x80) == 0) break
                s += 7
            }
            return r
        }
        try {
            while (i < b.size) {
                val tag = rv().toInt()
                val f = tag ushr 3
                when (tag and 7) {
                    0 -> m.getOrPut(f) { mutableListOf() }.add(rv())
                    2 -> {
                        val len = rv().toInt()
                        m.getOrPut(f) { mutableListOf() }.add(b.copyOfRange(i, i + len))
                        i += len
                    }
                    1 -> i += 8
                    5 -> i += 4
                    else -> return m
                }
            }
        } catch (_: Exception) {
        }
        return m
    }

    fun readFrame(ins: InputStream): ByteArray {
        var len = 0
        var shift = 0
        while (true) {
            val x = ins.read()
            if (x < 0) throw EOFException()
            len = len or ((x and 0x7F) shl shift)
            if ((x and 0x80) == 0) break
            shift += 7
        }
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = ins.read(buf, off, len - off)
            if (n < 0) throw EOFException()
            off += n
        }
        return buf
    }

    fun frame(msg: ByteArray): ByteArray = varint(msg.size.toLong()) + msg
}

/** תעודת לקוח עצמית (נוצרת בתוכנה ונשמרת בקבצי האפליקציה; הטלוויזיה זוכרת אותה אחרי צימוד). */
object Tls {
    private lateinit var dir: File
    private var cert: X509Certificate? = null
    private var priv: PrivateKey? = null

    fun init(filesDir: File) {
        dir = filesDir
    }

    @Synchronized
    fun ensureKey() {
        if (cert != null && priv != null) return
        val kf = File(dir, "client.pk8")
        val cf = File(dir, "client.crt")
        if (kf.exists() && cf.exists()) {
            try {
                priv = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
                cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(cf.inputStream()) as X509Certificate
                return
            } catch (_: Exception) {
            }
        }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val name = X500Name("CN=HaierRemote")
        val builder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 86_400_000L),
            Date(now + 3_650L * 86_400_000L), name, kp.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val c = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        kf.writeBytes(kp.private.encoded)
        cf.writeBytes(c.encoded)
        priv = kp.private
        cert = c
    }

    private class FixedKeyManager : X509KeyManager {
        override fun getClientAliases(t: String?, i: Array<Principal>?): Array<String> = arrayOf("c")
        override fun chooseClientAlias(k: Array<String>?, i: Array<Principal>?, s: Socket?): String = "c"
        override fun getServerAliases(t: String?, i: Array<Principal>?): Array<String>? = null
        override fun chooseServerAlias(t: String?, i: Array<Principal>?, s: Socket?): String? = null
        override fun getCertificateChain(a: String?): Array<X509Certificate> = arrayOf(cert!!)
        override fun getPrivateKey(a: String?): PrivateKey = priv!!
    }

    /**
     * הטלוויזיה משתמשת בתעודה עצמית, לכן אין אימות שרשרת. זה נכון רק לתקשורת ברשת הביתית
     * מול הטלוויזיה שהוזנה ידנית.
     */
    private class TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private fun factory(): SSLSocketFactory {
        ensureKey()
        val ctx = SSLContext.getInstance("TLSv1.2")
        ctx.init(arrayOf(FixedKeyManager()), arrayOf<TrustManager>(TrustAll()), null)
        return ctx.socketFactory
    }

    fun connect(host: String, port: Int): SSLSocket {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 8000)
        val s = factory().createSocket(plain, host, port, true) as SSLSocket
        s.useClientMode = true
        s.startHandshake()
        return s
    }

    fun clientPub(): RSAPublicKey {
        ensureKey()
        return cert!!.publicKey as RSAPublicKey
    }
}

/** צימוד עם הטלוויזיה (פורט 6467) – הטלוויזיה מציגה קוד בן 6 תווים. */
class Pairing(private val host: String) {
    private var sock: SSLSocket? = null
    private var serverKey: RSAPublicKey? = null

    private fun pm(body: ByteArray) = Pb.int(1, 2) + Pb.int(2, 200) + body

    private fun send(body: ByteArray) {
        val o = sock!!.outputStream
        o.write(Pb.frame(pm(body)))
        o.flush()
    }

    private fun recv(): Map<Int, List<Any>> {
        val m = Pb.parse(Pb.readFrame(sock!!.inputStream))
        val st = (m[2]?.firstOrNull() as? Long) ?: 0L
        if (st != 200L) throw IllegalStateException("סטטוס $st")
        return m
    }

    /** מתחיל צימוד. אחרי שחזר בהצלחה – הקוד מוצג על המסך וצריך לקרוא ל-finish. */
    fun begin() {
        val s = Tls.connect(host, 6467)
        s.soTimeout = 15000
        sock = s
        serverKey = s.session.peerCertificates[0].publicKey as RSAPublicKey
        send(Pb.bytes(10, Pb.str(1, "atvremote") + Pb.str(2, "HaierRemote")))
        recv()
        // קידוד הקסדצימלי באורך 6, תפקיד INPUT
        val enc = Pb.int(1, 3) + Pb.int(2, 6)
        send(Pb.bytes(20, Pb.bytes(1, enc) + Pb.int(3, 1)))
        recv()
        send(Pb.bytes(30, Pb.bytes(1, enc) + Pb.int(2, 1)))
        recv()
        s.soTimeout = 0
    }

    private fun unsigned(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    fun finish(code: String): Boolean {
        val c = code.trim().uppercase()
        if (c.length != 6 || !c.all { it in '0'..'9' || it in 'A'..'F' }) return false
        val tail = ByteArray(2) {
            ((Character.digit(c[2 + it * 2], 16) shl 4) or Character.digit(c[3 + it * 2], 16)).toByte()
        }
        val cp = Tls.clientPub()
        val sk = serverKey ?: return false
        val md = MessageDigest.getInstance("SHA-256")
        md.update(unsigned(cp.modulus))
        md.update(unsigned(cp.publicExponent))
        md.update(unsigned(sk.modulus))
        md.update(unsigned(sk.publicExponent))
        md.update(tail)
        send(Pb.bytes(40, Pb.bytes(1, md.digest())))
        sock!!.soTimeout = 15000
        recv()
        close()
        return true
    }

    fun close() {
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }
}

/** חיבור לשלט (פורט 6466). */
class RemoteClient(private val host: String, private val onState: (Boolean, String) -> Unit) {
    private var sock: SSLSocket? = null
    private val writer = Executors.newSingleThreadExecutor()

    @Volatile var ready = false
    @Volatile private var imeCounter = 0
    @Volatile private var fieldCounter = 0
    @Volatile private var closedByUs = false

    fun connect() {
        Thread { run() }.start()
    }

    private val seen = StringBuilder()
    private var t0 = 0L

    private fun run() {
        t0 = System.currentTimeMillis()
        try {
            val s = Tls.connect(host, 6466)
            sock = s
            val ins = s.inputStream
            while (true) {
                handle(Pb.parse(Pb.readFrame(ins)))
            }
        } catch (e: Exception) {
            if (!closedByUs) onState(false, "לא מחובר (${e.javaClass.simpleName}) אחרי ${(System.currentTimeMillis() - t0) / 1000}ש׳, התקבל: ${seen.toString().trim()}. מתחבר מחדש…")
        } finally {
            ready = false
        }
    }

    private fun handle(m: Map<Int, List<Any>>) {
        seen.append(m.keys.joinToString("+")).append(' ')
        if (seen.length > 60) seen.delete(0, seen.length - 60)
        if (m.containsKey(1)) {
            val info = Pb.str(1, "HaierRemote") + Pb.str(2, "Android") + Pb.int(3, 1) +
                Pb.str(4, "1") + Pb.str(5, "il.haier.remote") + Pb.str(6, "1.0")
            write(Pb.bytes(1, Pb.int(1, 622) + Pb.bytes(2, info)))
        }
        if (m.containsKey(2)) {
            write(Pb.bytes(2, Pb.int(1, 622)))
            ready = true
            onState(true, "מחובר לטלוויזיה")
        }
        (m[8]?.firstOrNull() as? ByteArray)?.let {
            val v = (Pb.parse(it)[1]?.firstOrNull() as? Long) ?: 0L
            write(Pb.bytes(9, Pb.int(1, v)))
        }
        (m[21]?.firstOrNull() as? ByteArray)?.let {
            val p = Pb.parse(it)
            imeCounter = ((p[1]?.firstOrNull() as? Long) ?: imeCounter.toLong()).toInt()
            fieldCounter = ((p[2]?.firstOrNull() as? Long) ?: fieldCounter.toLong()).toInt()
        }
        (m[20]?.firstOrNull() as? ByteArray)?.let {
            val st = Pb.parse(it)[2]?.firstOrNull() as? ByteArray
            if (st != null) {
                fieldCounter = ((Pb.parse(st)[1]?.firstOrNull() as? Long) ?: fieldCounter.toLong()).toInt()
            }
        }
    }

    private fun write(b: ByteArray) {
        try {
            writer.execute {
                try {
                    val o = sock?.outputStream ?: return@execute
                    o.write(Pb.frame(b))
                    o.flush()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    /** לחיצה קצרה על מקש אנדרואיד. */
    fun key(code: Int) = write(Pb.bytes(10, Pb.int(1, code) + Pb.int(2, 3)))

    /** פתיחת אפליקציה/קישור בטלוויזיה. */
    fun appLink(link: String) = write(Pb.bytes(90, Pb.str(1, link)))

    /** הקלדת טקסט בשדה שפתוח בטלוויזיה (גם עברית). */
    fun text(t: String) {
        if (t.isEmpty()) return
        val obj = Pb.int(1, t.length - 1) + Pb.int(2, t.length - 1) + Pb.str(3, t)
        val edit = Pb.int(1, 1) + Pb.bytes(2, obj)
        write(Pb.bytes(21, Pb.int(1, imeCounter) + Pb.int(2, fieldCounter) + Pb.bytes(3, edit)))
    }

    fun close() {
        closedByUs = true
        ready = false
        try {
            sock?.close()
        } catch (_: Exception) {
        }
        writer.shutdown()
    }
}
