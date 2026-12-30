// Derived from drpys 22261ad; GPL-3.0. See NOTICE.md.
package com.hongguotv.core.protocol

internal object VendorConstants {
    /**
     * 进程内固定的三个"这次冷启动"标识：cdid 与两个 session id。
     *
     * 官方这些值跨重启稳定（cdid 落盘、session 按进程），我们只在进程内固定——
     * 要的是"这台设备在请求里有一份自洽的会话上下文"，不是给风控做长期关联。
     */
    private val CDID = java.util.UUID.randomUUID().toString()
    private val COLD_START_SESSION = java.util.UUID.randomUUID().toString()
    private val NORMAL_SESSION = java.util.UUID.randomUUID().toString() + "#0"

    /**
     * 内容端点的公共 query（GP 渠道口径，74332）。
     *
     * **身份与机型都是参数，不是常量**：内置那对 `device_id` 已被平台拉黑，
     * 生产用 [DeviceRegister] 注册下发的一对；机型必须与注册档案 [DeviceProfile] 同源，
     * 否则"注册时是平板、签名时是手机"，风控一眼就能看出来。
     * 身份不设默认值：漏注入在编译期报错，而不是在线上静默回 200 空体。
     */
    fun device(
        identity: DeviceIdentity,
        profile: DeviceProfile = DeviceProfile.DEFAULT,
        /** 注册时用的 cdid；空 = 还没有身份（无签名通道），用一个进程内占位值。 */
        cdid: String = "",
        /** 注册响应下发的设备证明 token（klink_egdi）；空 = 档案里没有，不带空参数。 */
        klinkEgdi: String = "",
    ): LinkedHashMap<String, String> = linkedMapOf(
        "iid" to identity.installId,
        "device_id" to identity.deviceId,
        "ac" to "wifi",
        "channel" to profile.channel,
        "aid" to "8662",
        "app_name" to "novelread",
        "version_code" to profile.versionCode.toString(),
        "version_name" to profile.appVersion,
        "device_platform" to "android",
        "os" to "android",
        "ssmix" to "a",
        "device_type" to profile.model,
        "device_brand" to profile.brand,
        "language" to profile.language,
        "os_api" to profile.osApi.toString(),
        "os_version" to profile.osVersion,
        "manifest_version_code" to profile.versionCode.toString(),
        "resolution" to profile.signingResolution,
        "dpi" to profile.dpi.toString(),
        "update_version_code" to profile.versionCode.toString(),
        "host_abi" to profile.cpuAbi,
        "dragon_device_type" to profile.dragonDeviceType,
        "pv_player" to profile.versionCode.toString(),
        "compliance_status" to "0",
        "har_status" to "0",
        "need_personal_recommend" to "1",
        "player_so_load" to "1",
        "is_android_pad_screen" to if (profile.dragonDeviceType == "pad") "1" else "0",
        // 遥测类：官方每请求实时变化，我们按 spec 用固定值把形状填满
        "cdid" to cdid.ifEmpty { CDID },
        "normal_session_cnt_in_day" to "1",
        "cold_start_session_cnt_in_day" to "1",
        "normal_session_cnt_in_life" to "1",
        "cold_start_session_cnt_in_life" to "1",
        "normal_session_id" to NORMAL_SESSION,
        "cold_start_session_id" to COLD_START_SESSION,
        "sys_mini_window" to "0",
        "app_mini_window" to "0",
        "charging" to "0",
        "battery_pct" to "100",
        "screen_brightness" to "128",
        "down_speed" to "4300",
        "is_power_save_mode" to "0",
        "app_dark_mode" to "0",
        "sys_dark_mode" to "0",
        "font_scale" to "100",
        "network_type" to "1",
        "rom_version" to profile.romVersion,
        "current_volume" to "30",
    ).apply {
        // klink_egdi 居于模板末尾（官方顺序：…iid、device_id、klink_egdi 收尾）。
        // 档案里没有（旧版本注册的响应缺失）就不带，不发空参数。
        if (klinkEgdi.isNotBlank()) put("klink_egdi", klinkEgdi)
    }
    val sbox = decode64("+n0Ia5xZs0sEXznQOEqRmQBnpiCf9U2Ccybu3xhmgzOAAxn72f6uqqmwUsYL83klTni0NqxdGieeiNu9PGPsSRXBMB/cuFbUbM3KCUPINaPvHvSW0vwOcnuUhNHqRVpiAj/TEoE0K91+5ijypUYTATsh9mE3KSoN7Yyvv51cuyR2D3XkU4nhmI2xmmVwT1RMWKtub4sjxAcRDLrPoKSO2AU9FLLadMPX577Wf95IFj6FkKFVt3dCIsmGUC4X+WQxLJvxbRxEaOPpqJOXyzJX6+Vxaq3AzMfF/WAdoi1Hp+JRaV56zgpBtpWP97mH4DoGEIq1+FvV8LyS/3wvwugbQOwb2r26mJEMsiuDQTRn+wrYdrVGBVlhI3WQhyrjUBVMrLF5667llUcEaPCGPVGLD8qO5LlO8hKCvA7V9+8oJc9bXelqVQLhM76T5/WtnT45JKji+hdX0HoNCDDWuKON/QeaxB5uImSX0h2wv0VmP2zd2yeApxHcpsVS+MC2yFwAc2B7oBkTqsk1SEvTpM2fmfMQREBUfin0Bh+iq6EvPPavhWI2IX9e3yAas7Tm/3KEj2UmlFp36kN4x0rMLBRrxuh0U/zUHM4xcAMYjJY4MonxOl/X+alpt2M3WMI7w3HLnpIBigtNiJu7T21v4P6lSd5WFgntnMEt7oF92XzRLkJbTcGmXepE/UVOG6E/0YnhfS+q26utWcuxzpooyeD2cDlK1/8w9d28VzsRjbLuALbmGlp8+d7EzS6Au7lMpZ+ECMZvQmzwJ+eLOpxR+2chdUExp8ogQyq3v9l68rX4jCwjg0+PYKAEEzcU4wHFY2ZcdIHfWL1okD3SszT0GZMyKdZJrg1L2AeerB4tC0C4crp2EHGo5FYdSP7lwkeR2ocmnR+Ia8CYviUJlzOjhRZef9xuVOn3qcjow3fQgivsAmKKkg4+sA8F8/GWeDiGNhg8JM8KtFPMYWWkx5TVFX5t73kiNRJqjlIGVXtGZFCV4gzt0xcDopuZ6xz8r9Rzafpf9ywev8jh8592gHFIqpStZPuJxmDDMrNN0uBE3V+oscdoIzTJbRJ/t+sVvqnReJOgDJKk10fjisJwqyZBmnmn2BSFj8BvVtCMEbkuPOKdzw7eA11GPs04Qw8zWtkaZWwiO/wwpojqN6K0jY5RnNZA7vn4hPSul+nKCkVnVwQvg1zVxcSCtqORmB9KrJaBbssbCQivGJVJfVTt+hYxOtq4ZvWl8f4QAQZ0zGPffCgl9s6yT4vlvIdpu4YhBwA25wtQWZsc6GJYGWHyvSdeuh3mmUI9DSq13Fsp8C1MU3tqc04/df9LoTUXVXI5INOw/e8C7Hd+5CvbkMEFnnrUUmskEw==")
    val hashTable = intArrayOf(0xebb64faf.toInt(),0x7aadcc2.toInt(),0xcf3187bf.toInt(),0xe01138ff.toInt(),0x6d0bfcff.toInt(),0x5a30a3be.toInt(),0xb41ad638.toInt(),0x34180eb8.toInt(),0xf233eb6f.toInt(),0xb1a584cc.toInt(),0xccc30dc7.toInt(),0x47d1db51.toInt(),0xd55653de.toInt(),0x70a84fa1.toInt(),0x57473c12.toInt(),0xf76f0288.toInt(),0x2c077f0a.toInt(),0xda0dcad0.toInt(),0xfbb86f6c.toInt(),0xfdc4cf00.toInt(),0x688a020d.toInt(),0xe676c6a6.toInt(),0x8cd6338b.toInt(),0x1a3c8d0e.toInt(),0xcce8b06b.toInt(),0x6ad0ed0b.toInt(),0xa0522717.toInt(),0xdc71ac83.toInt(),0x2285db71.toInt(),0xd5b4dda6.toInt(),0x736f8650.toInt(),0x6560306c.toInt(),0x617ce2a6.toInt(),0xe423417e.toInt(),0xa40e143.toInt(),0x544e4032.toInt(),0x88dffb2a.toInt(),0x716c1ae0.toInt(),0x4c467a88.toInt(),0x5b23bb3.toInt(),0xe1d0b866.toInt(),0xbaa3dcb8.toInt(),0xae3374d3.toInt(),0xc3381a50.toInt(),0x1702f75b.toInt(),0xfe6da368.toInt(),0xf0b4cf48.toInt(),0x4e0ffbb8.toInt(),0x72aad10d.toInt(),0x26c53a3d.toInt(),0xf2bce0f6.toInt(),0xb4557581.toInt(),0x4a257fdd.toInt(),0x8c3182a2.toInt(),0xab0b3b86.toInt(),0x3d5dfb14.toInt(),0x4f103634.toInt(),0xd37b52d7.toInt(),0x444eff16.toInt(),0xeb0a33d1.toInt(),0x6ca86f6e.toInt(),0x284ba7.toInt(),0x8387cfa.toInt(),0x5fb37586.toInt())
}
