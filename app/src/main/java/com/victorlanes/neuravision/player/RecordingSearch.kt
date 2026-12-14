package com.victorlanes.neuravision.player

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pergunta ao DVR/NVR Intelbras/Dahua (API HTTP "mediaFileFind") em quais horários existe gravação.
 * Rode fora da thread principal.
 */
class RecordingSearch(host: String, port: Int, user: String, pass: String) {

    /** Um trecho gravado. [event] = true quando é gravação por movimento/alarme. */
    data class Segment(val start: Long, val end: Long, val event: Boolean) {
        val duration get() = end - start
    }

    private val http = DahuaHttp(host, port, user, pass)

    companion object {
        const val WRONG_PORT = "a porta HTTP respondeu uma página da web em vez do DVR (provavelmente o roteador). " +
            "No cadastro, em Portas, coloque a porta HTTP externa que o roteador redireciona para o DVR"
    }
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getDefault() }

    /** Lista os trechos gravados de um canal entre [from] e [to] (milissegundos). */
    @Synchronized
    fun find(channel: Int, from: Long, to: Long): List<Segment> {
        val base = "/cgi-bin/mediaFileFind.cgi"
        val created = http.request("$base?action=factory.create")
        if (created.code == 404) throw IllegalStateException("este DVR não tem a busca de gravações por HTTP (404)")
        if (created.html) throw IllegalStateException(WRONG_PORT)
        if (!created.ok) throw IllegalStateException("DVR respondeu HTTP ${created.code} ao iniciar a busca")
        val obj = created.pairs()["result"]?.takeIf { it.isNotBlank() }
            ?: created.body.trim().takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            ?: throw IllegalStateException("resposta inesperada do DVR: ${created.body.take(60)}")

        val out = mutableListOf<Segment>()
        try {
            val cond = "$base?action=findFile&object=$obj" +
                "&condition.Channel=$channel" +
                "&condition.StartTime=${enc(fmt.format(from))}" +
                "&condition.EndTime=${enc(fmt.format(to))}"
            // alguns firmwares exigem o tipo "dav", outros recusam: tenta com e sem
            var ok = accepted(http.request("$cond&condition.Types[0]=dav"))
            if (!ok) ok = accepted(http.request(cond))
            if (!ok) return emptyList()        // o DVR diz que não há nada gravado no período

            var guard = 0
            while (guard++ < 50) {
                val r = http.request("$base?action=findNextFile&object=$obj&count=100")
                if (!r.ok) break
                val page = r.pairs()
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
                    if (en > st) out.add(Segment(st, en, event))
                }
                if (found < 100) break
            }
        } finally {
            try { http.request("$base?action=close&object=$obj") } catch (e: Exception) {}
            try { http.request("$base?action=destroy&object=$obj") } catch (e: Exception) {}
        }
        return merge(out.sortedBy { it.start })
    }

    private fun accepted(r: DahuaHttp.Resp): Boolean {
        if (!r.ok) return false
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

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
