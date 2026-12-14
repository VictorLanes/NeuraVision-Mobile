package com.victorlanes.neuravision.player

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Cliente HTTP da API dos DVR/NVR Intelbras/Dahua (CGI), com autenticação Digest (ou Basic).
 * Rode fora da thread principal.
 */
class DahuaHttp(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val pass: String,
    private val connectTimeout: Int = 5000,
    private val readTimeout: Int = 8000
) {
    class AuthException : Exception("Usuário ou senha recusados pelo DVR")

    class Resp(val code: Int, val body: String, val wwwAuth: String?) {
        val ok get() = code in 200..299
        /** A porta respondeu uma página web (roteador / outro aparelho), não a API do DVR. */
        val html get() = body.trimStart().startsWith("<")
        /** Corpo no formato chave=valor (uma por linha). */
        fun pairs(): Map<String, String> {
            val m = LinkedHashMap<String, String>()
            body.lineSequence().forEach { line ->
                val i = line.indexOf('=')
                if (i > 0) m[line.substring(0, i).trim()] = line.substring(i + 1).trim()
            }
            return m
        }
    }

    private var digest: Map<String, String>? = null
    private var basic = false
    private var nc = 0

    /** GET autenticado. Só lança exceção se a senha for recusada ou a rede falhar. */
    fun request(pathAndQuery: String): Resp {
        val first = open(pathAndQuery, authHeader(pathAndQuery))
        if (first.code != 401) return first
        val challenge = first.wwwAuth ?: throw AuthException()
        if (challenge.startsWith("Digest", true)) {
            digest = parseChallenge(challenge); basic = false
        } else {
            digest = null; basic = true
        }
        nc = 0
        val retry = open(pathAndQuery, authHeader(pathAndQuery))
        if (retry.code == 401) throw AuthException()
        return retry
    }

    private fun open(pathAndQuery: String, auth: String?): Resp {
        val c = URL("http://$host:$port$pathAndQuery").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = connectTimeout
            c.readTimeout = readTimeout
            c.instanceFollowRedirects = false
            if (auth != null) c.setRequestProperty("Authorization", auth)
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Resp(code, body, c.getHeaderField("WWW-Authenticate"))
        } finally {
            c.disconnect()
        }
    }

    private fun authHeader(uri: String): String? {
        val d = digest
        if (d == null) {
            if (!basic) return null
            val token = android.util.Base64.encodeToString("$user:$pass".toByteArray(), android.util.Base64.NO_WRAP)
            return "Basic $token"
        }
        val realm = d["realm"] ?: ""
        val nonce = d["nonce"] ?: ""
        val qop = d["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val ha1 = md5("$user:$realm:$pass")
        val ha2 = md5("GET:$uri")
        val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\"")
        if (qop != null) {
            nc++
            val ncStr = String.format(Locale.US, "%08x", nc)
            val cnonce = md5(System.nanoTime().toString()).substring(0, 16)
            val resp = md5("$ha1:$nonce:$ncStr:$cnonce:$qop:$ha2")
            sb.append(", qop=$qop, nc=$ncStr, cnonce=\"$cnonce\", response=\"$resp\"")
        } else {
            sb.append(", response=\"${md5("$ha1:$nonce:$ha2")}\"")
        }
        d["opaque"]?.let { sb.append(", opaque=\"$it\"") }
        d["algorithm"]?.let { sb.append(", algorithm=$it") }
        return sb.toString()
    }

    private fun parseChallenge(h: String): Map<String, String> {
        val m = HashMap<String, String>()
        Regex("(\\w+)=(\"([^\"]*)\"|([^,\\s]+))").findAll(h.substringAfter(' ')).forEach {
            m[it.groupValues[1].lowercase()] = it.groupValues[3].ifEmpty { it.groupValues[4] }
        }
        return m
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
