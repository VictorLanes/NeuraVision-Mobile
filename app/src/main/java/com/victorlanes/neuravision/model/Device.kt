package com.victorlanes.neuravision.model

import java.util.UUID

/**
 * Um equipamento (DVR/NVR/câmera) que o app vai ver.
 *
 * - [hostLocal]  IP na rede do estabelecimento (ex.: 192.168.1.108) — usado quando o celular está no Wi-Fi do local.
 * - [hostRemote] endereço de fora: DDNS (ex.: loja.ddns-intelbras.com.br) ou IP público — usado quando está longe.
 * - [port]       porta RTSP (padrão 554; se o roteador redireciona outra porta externa, use [portRemote]).
 * - [path]       modelo do caminho RTSP. Vazio = padrão Intelbras/Dahua. Use {ch} e {st} para canal e substream.
 * - [channelNames] nomes das câmeras lidos do DVR (posição 0 = canal [startChannel]).
 */
data class Device(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var hostLocal: String = "",
    var hostRemote: String = "",
    var port: Int = 554,
    var portRemote: Int = 0,          // 0 = mesma porta local (roteador redireciona igual)
    var user: String = "admin",
    var pass: String = "",
    var channels: Int = 4,
    var path: String = "",            // vazio = /cam/realmonitor?channel={ch}&subtype={st}
    var startChannel: Int = 1,
    var httpPort: Int = 80,           // porta web do DVR (lista de gravações / detecção automática)
    var httpPortRemote: Int = 0,      // 0 = mesma porta HTTP local
    var model: String = "",           // modelo detectado (ex.: MHDX 1104)
    var channelNames: List<String>? = null
) {
    fun portFor(remote: Boolean): Int = if (remote && portRemote > 0) portRemote else port

    fun httpPortFor(remote: Boolean): Int {
        val p = if (httpPort > 0) httpPort else 80
        return if (remote && httpPortRemote > 0) httpPortRemote else p
    }

    fun hasRemote(): Boolean = hostRemote.isNotBlank()
    fun hasLocal(): Boolean = hostLocal.isNotBlank()

    /** Lista dos canais (números usados nas URLs). */
    fun channelList(): List<Int> = (0 until channels).map { startChannel + it }

    /** Nome da câmera (do DVR) ou "Câmera N". */
    fun cameraName(channel: Int): String {
        val n = channelNames?.getOrNull(channel - startChannel)?.trim()
        return if (n.isNullOrEmpty()) "Câmera $channel" else n
    }
}
