package com.victorlanes.neuravision.player

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pergunta ao DVR/NVR Intelbras/Dahua (API HTTP "mediaFileFind") em quais horários existe gravação.
 * Usa a porta HTTP do equipamento, com autenticação Digest (ou Basic, se for o caso).
 * Rode fora da thread principal.
 */
class RecordingSearch(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val pass: String
) {

    /** Um trecho gravado. [event] = true quando é gravação por movimento/alarme (pinta de outra cor). */
    data class Segment(val start: Long, val end: Long, val event: Boolean)

    class AuthException : Exception("Usuário ou senha recusados pelo DVR")

    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getDefault() }

    // ------------------------------------------------------------------ busca

    /** Lista os trechos gravados de um canal entre [from] e [to] (milissegundos). */
    fun find(channel: Int, from: Long, to: Long): List<Segment> {
        val base = "/cgi-bin/mediaFileFind.cgi"
        val created = request("$base?action=factory.create")
        if (created.code == 404) throw IllegalStateException("este DVR não tem a busca de gravações por HTTP (404)")
        if (created.code !in 200..299) throw IllegalStateException("DVR respondeu HTTP ${created.code} ao iniciar a busca")
        val obj = parse(created.body)["result"]?.takeIf { it.isNotBlank() }
            ?: created.body.trim().takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            ?: throw IllegalStateException("resposta inesperada do DVR: ${created.body.take(60)}")

        val out = mutableListOf<Segment>()
        try {
            val cond = "$base?action=findFile&object=$obj" +
                "&condition.Channel=$channel" +
                "&condition.StartTime=${enc(fmt.format(from))}" +
                "&condition.EndTime=${enc(fmt.format(to))}"
            // alguns firmwares exigem o tipo "dav", outros recusam: tenta com e sem
            var ok = accepted(request("$cond&condition.Types[0]=dav"))
            if (!ok) ok = accepted(request(cond))
            if (!ok) return emptyList()        // o DVR diz que não há nada gravado no período

            var guard = 0
            while (guard++ < 50) {
                val r = request("$base?action=findNextFile&object=$obj&count=100")
                if (r.code !in 200..299) break
                val page = parse(r.body)
                val found = page["found"]?.toIntOrNull() ?: 0
                if (found <= 0) break
                for (i in 0 until found) {
                    val st = page["items[$i].StartTime"]?.let { parseDate(it) } ?: continue
                    val en = page["items[$i].EndTime"]?.let { parseDate(it) } ?: continue
                    val flags = page.filterKeys {
                        it.startsWith("items[$i].Flags") || it.startsWith("items[$i].Events")
                    }.values.joinToString(" ")
                    val event = flags.contains("Event", true) || flags.contains("Motion", true) ||
                        flags.contains("Alarm", true)
                    out.add(Segment(st, en, event))
                }
                if (found < 100) break
            }
        } finally {
            try { request("$base?action=close&object=$obj") } catch (e: Exception) {}
            try { request("$base?action=destroy&object=$obj") } catch (e: Exception) {}
        }
        return merge(out.sortedBy { it.start })
    }

    private fun accepted(r: Resp): Boolean {
        if (r.code !in 200..299) return false
        val t = r.body.trim()
        return !(t.startsWith("Error", true) || t.equals("false", true))
    }

    /** Junta trechos colados (o DVR costuma quebrar a gravação em arquivos de 1 h). */
    private fun merge(list: List<Segment>): List<Segment> {
        val res = mutableListOf<Segment>()
        for (s in list) {
            val last = res.lastOrNull()
            if (last != null && last.event == s.event && s.start - last.end <= 2_000) {
                res[res.size - 1] = last.copy(end = maxOf(last.end, s.end))
            } else res.add(s)
        }
        return res
    }

    private fun parseDate(s: String): Long? {
        val t = s.trim().replace('T', ' ')
        return try { fmt.parse(t)?.time } catch (e: Exception) {
            try { SimpleDateFormat("yyyy-M-d H:m:s", Locale.US).parse(t)?.time } catch (e2: Exception) { null }
        }
    }

    private fun parse(body: String): Map<String, String> {
        val m = HashMap<String, String>()
        body.lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) m[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        return m
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ------------------------------------------------------------------ HTTP + Digest

    private var digest: Map<String, String>? = null
    private var nc = 0

    private fun request(pathAndQuery: String): Resp {
        val first = open(pathAndQuery, authHeader(pathAndQuery))
        if (first.code != 401) return first
        val challenge = first.wwwAuth ?: throw AuthException()
        digest = if (challenge.startsWith("Digest", true)) parseChallenge(challenge) else null
        nc = 0
        val retry = open(pathAndQuery, authHeader(pathAndQuery, basicFallback = digest == null))
        if (retry.code == 401) throw AuthException()
        return retry
    }

    private class Resp(val code: Int, val body: String, val wwwAuth: String?)

    private fun open(pathAndQuery: String, auth: String?): Resp {
        val c = URL("http://$host:$port$pathAndQuery").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            if (auth != null) c.setRequestProperty("Authorization", auth)
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return Resp(code, body, c.getHeaderField("WWW-Authenticate"))
        } finally {
            c.disconnect()
        }
    }

    private fun authHeader(uri: String, basicFallback: Boolean = false): String? {
        val d = digest
        if (d == null) {
            if (!basicFallback) return null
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
