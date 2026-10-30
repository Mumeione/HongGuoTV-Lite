package com.hongguotv.core.protocol

import org.json.JSONArray
import org.json.JSONObject

/**
 * 批量取流的请求体（`multi_video_model/player|preload`）。
 *
 * body 拼不出模板（vid 列表随当前集变化），所以端点表里声明 `binary: true`，
 * 由这里生成字节，再交给 `RequestSigner.signWithBody` 压缩与签名——**压缩不在调用方做**。
 *
 * 形状按 2026-10-30 GP 抓包逐字复刻（字段顺序也是照抄的）；协议口径见 PROTOCOL.md「取流」。
 */
object MultiVideoRequest {

    const val SCENE_PLAYER = "player"
    const val SCENE_PRELOAD = "preload"

    /** 请求侧的内容类型分组：短剧。官方样本里还会出现 `1001`（另一内容类型），与我们无关。 */
    private const val SHORT_PLAY_BUCKET = "1004"

    /** 端点表里的 id，调用方不必记字符串。 */
    fun endpointId(scene: String): String = when (scene) {
        SCENE_PLAYER -> "videoMultiPlayer"
        SCENE_PRELOAD -> "videoMultiPreload"
        else -> throw IllegalArgumentException("未知取流场景：$scene")
    }

    /** gzip 之前的明文 body；压缩由签名器按端点声明完成。 */
    fun body(vids: List<String>, scene: String): ByteArray {
        require(vids.isNotEmpty()) { "批量取流至少要一个 vid" }
        require(vids.all { it.isNotBlank() }) { "批量取流不接受空 vid" }
        val biz = JSONObject().apply {
            put("detail_page_version", 0)
            put("device_level", 3)
            put("disable_digg_stat", false)
            put("disable_video_relate_book", false)
            put("need_all_video_definition", true)
            put("need_mp4_align", false)
            put("use_os_player", false)
            put("use_server_dns", true)
            put("use_server_dns_scene", "cold_start_stage")
            put("video_platform", 1024)
        }
        return JSONObject().apply {
            put("biz_param", biz)
            put("dr_scene", scene)
            put("mixed_video_id_map", JSONObject().put(SHORT_PLAY_BUCKET, JSONArray(vids)))
        }.toString().toByteArray(Charsets.UTF_8)
    }
}
