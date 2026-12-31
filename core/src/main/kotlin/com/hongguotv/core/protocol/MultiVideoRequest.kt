package com.hongguotv.core.protocol

/**
 * 播放取流的请求体（V5 单 vid，`multi_video_model/player/v1`）。
 *
 * body 由调用方拼（`binary: true`），签名器 [PlaybackV5Signer] 负责 gzip 与 `x-ss-stub`——
 * 压缩不在调用方做，签名与 stub 覆盖的是实际发出的压缩字节。
 *
 * 字段序与 openhongguo 0.4.2 `PlaybackV5Body` 一致。`device_level=1` 是关键：
 * 设 3 会让服务端把 1080p 以下码流换成 bytevc2（2026-11-18 实测），本项目的解码链解不了。
 */
object MultiVideoRequest {

    const val SCENE_PLAYER = "player"

    /** 端点表里的 id，调用方不必记字符串。 */
    fun endpointId(scene: String): String = when (scene) {
        SCENE_PLAYER -> "videoMultiPlayer"
        else -> throw IllegalArgumentException("未知取流场景：$scene")
    }

    /** 明文 body（单 vid，固定字节序）。 */
    fun body(vid: String): ByteArray {
        require(vid.isNotBlank()) { "取流 vid 不能为空" }
        return (
            "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":1,\"disable_digg_stat\":false," +
                "\"disable_video_relate_book\":false,\"need_all_video_definition\":true,\"need_mp4_align\":false," +
                "\"use_os_player\":false,\"use_server_dns\":false,\"video_platform\":1024}," +
                "\"mixed_video_id_map\":{\"1004\":[\"$vid\"]},\"dr_scene\":\"player\"}"
            ).toByteArray(Charsets.UTF_8)
    }
}
