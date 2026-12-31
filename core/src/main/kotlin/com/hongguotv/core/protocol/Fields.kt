package com.hongguotv.core.protocol

/**
 * 上游响应字段名。全部集中在这一处。
 *
 * 这些字符串是全项目最容易被上游改掉的东西：改一个名字，旧实现要动 5 个文件 13 处
 * （解析、测试、Node 参考、诊断脚本、生成物）。在这里它是一个常量，改一行。
 *
 * 约定：只放**字段名与协议常量**，不放业务判定。像"celebrities 为空即漫剧"这种规则，
 * 属于 data 层的映射，写在这里会把协议形状和业务语义重新粘回去。
 */
object Fields {

    /** 响应信封。上游两种大小写混用，两套都留着，解析时按序取。 */
    object Envelope {
        const val CODE = "code"
        const val CODE_CAP = "Code"
        const val MESSAGE = "message"
        const val MESSAGE_CAP = "Message"
        const val DATA = "data"

        /** 取流的业务状态另有一层：`BaseResp.StatusCode`（码表见 UpstreamCodes）。 */
        const val BASE_RESP = "BaseResp"
        const val STATUS_CODE = "StatusCode"
        const val STATUS_MESSAGE = "StatusMessage"
    }

    /** 卡片：搜索结果与相关作品 cell 共用这套字段（部分缺失属正常）。 */
    object Card {
        const val SERIES_ID = "series_id"
        const val SERIES_NAME = "series_name"
        const val SERIES_TITLE = "series_title"
        const val SERIES_COVER = "series_cover"
        const val SERIES_INTRO = "series_intro"
        const val EPISODE_CNT = "episode_cnt"
        const val EPISODE_RIGHT_TEXT = "episode_right_text"
        const val SERIES_EPISODE_INFO = "series_episode_info"
        const val CELEBRITIES = "celebrities"
        const val TAGS = "tags"
        const val CATEGORY_LIST = "category_list"

        /**
         * 分类的第三种形态：**字符串形式的 JSON 数组**（plan / 相关作品卡片用它）。
         * 只读前两者会让"分类时有时无"——同一个系列，搜索卡有、季线卡片没有。
         */
        const val CATEGORY_SCHEMA = "category_schema"
        const val CREATE_TIME = "create_time"
        const val VIDEO_DATA = "video_data"
        const val NAME = "name"
        const val COVER = "cover"
        const val TITLE = "title"
        const val VIDEO_DESC = "video_desc"
        /** 搜索卡片两层：外层给展示字段，内层 `video_detail` 才有完整剧名/封面/集数/分类。 */
        const val VIDEO_DETAIL = "video_detail"
    }

    /**
     * 「相关作品」cell：季线的唯一事实来源。
     * 卡片本体的字段（series_id / cover / title / video_desc / episode_cnt）与 [Card] 共用，
     * 这里只列 plan 特有的。
     */
    object Plan {
        const val SHOW_TYPE = "show_type"

        /** show_type 里代表「相关作品」的那个值。改它等于换数据源。 */
        const val SHOW_TYPE_RELATED = 547

        const val VIDEO_DATA = "video_data"
        const val TAG_INFO = "tag_info"
        const val TAG_TEXT = "text"

        /** 卡片在系列里的季序号（服务端给，比 tag 文案可靠）。 */
        const val SEASON_INDEX = "season_index"
    }

    /** 详情：全集清单与分类。 */
    object Detail {
        const val VIDEO_DATA = "video_data"
        const val VIDEO_LIST = "video_list"
        const val VID = "vid"
        const val VID_INDEX = "vid_index"
        const val SERIES_ID = "series_id"
        const val SERIES_TITLE = "series_title"
        const val SERIES_NAME = "series_name"
        const val SERIES_COVER = "series_cover"
        const val SERIES_INTRO = "series_intro"
        const val EPISODE_CNT = "episode_cnt"

        /** 分类在 category_schema（JSON 字符串）里，详情响应没有 tags。 */
        const val CATEGORY_SCHEMA = "category_schema"
        const val SECONDARY_INFOS = "secondary_infos"
        const val DATA_TYPE = "data_type"
        const val DATA_TYPE_CATEGORY = 3
        const val CONTENT = "content"

        /** 这一季在系列里的序号；0/缺失 = 同 IP 作品（不是任何季线的一季）。 */
        const val SEASON_INDEX = "season_index"

        /** 所属专辑 id：同一系列的各季共用。同 IP 作品的这个字段是空的。 */
        const val RELATED_ALBUM_ID = "related_album_id"
    }

    /** 取流：video_model → fallback_api → video_list。 */
    object Stream {
        const val VIDEO_MODEL = "video_model"
        const val FALLBACK_API = "fallback_api"
        const val VIDEO_INFO = "video_info"
        const val VIDEO_LIST = "video_list"
        const val MAIN_URL = "main_url"
        const val CODEC_TYPE = "codec_type"
        const val QUALITY_DESC = "quality_desc"
        const val HEIGHT = "height"
        const val VHEIGHT = "vheight"
        const val QUALITY = "quality"
        const val KEY_SEED = "key_seed"
        const val SPADE_A = "spade_a"

        /**
         * 取流响应（multi_video_model）的两层：桶级 `expire_time`（epoch 秒）与内层
         * `video_list`（数组，清晰度在 [VIDEO_META]、密钥在 [ENCRYPT_INFO]）。
         */
        const val EXPIRE_TIME = "expire_time"
        const val VIDEO_META = "video_meta"
        const val DEFINITION = "definition"
        const val ENCRYPT_INFO = "encrypt_info"

        /** DASH 形态：只有分片视频/音轨，没有 muxed 的 `video_list`。 */
        const val DYNAMIC_VIDEO_LIST = "dynamic_video_list"

        /** 这些编码在 Android 的 MP4 提取器里可能只有音轨没有视频轨，必须排除。 */
        val INCOMPATIBLE_CODECS = setOf("bytevc2", "bvc2")
    }

    /**
     * App 内搜索（`/reading/bookapi/search/tab/v`）：`search_tabs[]` 里 `tab_type=11` 是「综合」。
     * 分类不靠解析卡片判断，而是由服务端按 `selected_items` 过滤；卡片字段与 [Card] 共用。
     */
    object Search {
        const val SEARCH_TABS = "search_tabs"
        const val TAB_TYPE = "tab_type"
        /** `tab_type=11`「综合」：匿名只有这一档有数据（别拿它当真人剧档，真人剧靠 `selected_items`）。 */
        const val TAB_COMPREHENSIVE = 11
        const val DATA = "data"
        const val HAS_MORE = "has_more"
        const val NEXT_OFFSET = "next_offset"
        const val SEARCH_ID = "search_id"
        const val PASSBACK = "passback"
        const val LYNX_DATA = "lynx_data"
        const val CELL_DATA = "cell_data"
    }

    /** App 内搜索联想（`/reading/bookapi/search/suggest/v1/`）：`data.query_result` 是词，`_v2` 带内容 ID。 */
    object Suggest {
        const val DATA = "data"
        const val QUERY_RESULT = "query_result"
        const val QUERY_RESULT_V2 = "query_result_v2"
        const val NAME = "name"
    }
}
