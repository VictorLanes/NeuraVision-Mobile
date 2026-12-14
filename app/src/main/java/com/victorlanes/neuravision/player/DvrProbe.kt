package com.victorlanes.neuravision.player

/**
 * "Testar conexão" do cadastro: verifica as portas e lê do DVR o modelo, a quantidade
 * de câmeras e o nome de cada uma. Rode fora da thread principal.
 */
object DvrProbe {

    data class Result(
        val host: String,
        val remote: Boolean,
        val rtspOk: Boolean,
        val httpOk: Boolean,
        val loginOk: Boolean,
        val model: String = "",
        val channelNames: List<String> = emptyList(),
        val message: String = ""
    ) {
        val channels get() = channelNames.size
    }

    fun run(host: String, remote: Boolean, rtspPort: Int, httpPort: Int, user: String, pass: String): Result {
        val rtspOk = Rtsp.reachable(host, rtspPort, 3000)
        val httpOk = Rtsp.reachable(host, httpPort, 3000)
        if (!httpOk) {
            return Result(host, remote, rtspOk, false, false,
                message = if (rtspOk) "Vídeo OK. A porta HTTP $httpPort não respondeu (detecção automática e linha do tempo precisam dela)."
                          else "O equipamento não respondeu nas portas $rtspPort (RTSP) e $httpPort (HTTP).")
        }
        val http = DahuaHttp(host, httpPort, user, pass)
        return try {
            // a porta abre, mas quem responde é outro aparelho (ex.: página do roteador)
            val probe = http.request("/cgi-bin/magicBox.cgi?action=getDeviceType")
            if (probe.html) {
                return Result(host, remote, rtspOk, true, false,
                    message = "A porta $httpPort respondeu uma página da web, não o DVR (provavelmente o roteador). " +
                        "Use a porta HTTP que o roteador redireciona para o DVR.")
            }
            // modelo
            var model = ""
            for (q in listOf("magicBox.cgi?action=getDeviceType", "magicBox.cgi?action=getMachineName")) {
                val r = http.request("/cgi-bin/$q")
                if (r.ok) {
                    val p = r.pairs()
                    model = (p["type"] ?: p["name"] ?: "").trim()
                    if (model.isNotEmpty()) break
                }
            }
            // nomes das câmeras (a quantidade de entradas = nº de canais)
            val names = mutableListOf<String>()
            val t = http.request("/cgi-bin/configManager.cgi?action=getConfig&name=ChannelTitle")
            if (t.ok) {
                val p = t.pairs()
                val idx = p.keys.mapNotNull { Regex("ChannelTitle\\[(\\d+)]").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                    .distinct().sorted()
                for (i in idx) names.add(p["table.ChannelTitle[$i].Name"] ?: p["ChannelTitle[$i].Name"] ?: "Câmera ${i + 1}")
            }
            if (names.isEmpty()) {
                val c = http.request("/cgi-bin/devVideoInput.cgi?action=getCollect")
                val n = if (c.ok) c.pairs()["result"]?.toIntOrNull() ?: 0 else 0
                for (i in 0 until n) names.add("Câmera ${i + 1}")
            }
            Result(host, remote, rtspOk, true, true, model, names,
                if (rtspOk) "Tudo certo!" else "Login OK, mas a porta RTSP $rtspPort não respondeu (o vídeo precisa dela).")
        } catch (e: DahuaHttp.AuthException) {
            Result(host, remote, rtspOk, true, false, message = "Usuário ou senha incorretos.")
        } catch (e: Exception) {
            Result(host, remote, rtspOk, true, false, message = "Não consegui ler os dados do DVR: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
