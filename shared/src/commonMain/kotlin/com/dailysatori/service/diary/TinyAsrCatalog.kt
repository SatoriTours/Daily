package com.dailysatori.service.diary

/**
 * Pinned TinyASR model release (TelegramMessenger/TinyASR @ 688bb321efd4609a4ff1378647faba0a6ce4e48e).
 * Hashes are SHA-256 of the Hugging Face LFS payload / decompressed file (Apache-2.0, TinyASR version 10).
 */
data class TinyAsrFile(
    val key: String,
    val compressedName: String,
    val unpackedName: String,
    val url: String,
    val compressedSize: Long,
    val compressedSha256: String,
    val unpackedSize: Long,
    val unpackedSha256: String,
    val version: Int,
)

data class TinyAsrModelInfo(
    val id: String,
    val displayName: String,
    val languageCode: String,
    val file: TinyAsrFile,
)

object TinyAsrCatalog {
    const val PROVIDER_ID = "tinyasr"
    const val DEFAULT_MODEL = "zh-Hans"
    const val LIBRARY_VERSION = 10
    const val RELEASE = "688bb321efd4609a4ff1378647faba0a6ce4e48e"
    const val BASE_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/$RELEASE/models/"

    val models: List<TinyAsrModelInfo> = listOf(
        TinyAsrModelInfo(
            id = "zh-Hans",
            displayName = "中文（简体）",
            languageCode = "zh-Hans",
            file = TinyAsrFile(
                key = "asr_zh", compressedName = "zh.tzf.gz", unpackedName = "zh.tzf",
                url = BASE_URL + "zh.tzf.gz",
                compressedSize = 37_248_428L,
                compressedSha256 = "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59",
                unpackedSize = 49_852_403L,
                unpackedSha256 = "77e634e6b16298862169df056b9f279dc9d4fd13f982eccc4f690c86a35e1bdd",
                version = 10,
            ),
        ),
        TinyAsrModelInfo(
            id = "en",
            displayName = "English",
            languageCode = "en",
            file = TinyAsrFile(
                key = "asr_en", compressedName = "en-ru-uk.tzf.gz", unpackedName = "en-ru-uk.tzf",
                url = BASE_URL + "en-ru-uk.tzf.gz",
                compressedSize = 33_400_935L,
                compressedSha256 = "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
                unpackedSize = 38_257_705L,
                unpackedSha256 = "78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69",
                version = 10,
            ),
        ),
    )

    val vadFile = TinyAsrFile(
        key = "silero_vad", compressedName = "silero_vad.onnx.gz", unpackedName = "silero_vad.onnx",
        url = BASE_URL + "silero_vad.onnx.gz",
        compressedSize = 1_936_861L,
        compressedSha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
        unpackedSize = 2_204_103L,
        unpackedSha256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
        version = 10,
    )
    val paraFile = TinyAsrFile(
        key = "tinypar", compressedName = "tinypar.tpar.gz", unpackedName = "tinypar.tpar",
        url = BASE_URL + "tinypar.tpar.gz",
        compressedSize = 714_826L,
        compressedSha256 = "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50",
        unpackedSize = 809_036L,
        unpackedSha256 = "0a1d94dd4580a67ba3a38946ff66681e2640bf02e411604410a12b6103896ac9",
        version = 10,
    )

    val modelIds: List<String> = models.map { it.id }

    fun model(id: String): TinyAsrModelInfo? = models.firstOrNull { it.id == id }

    fun filesFor(id: String): List<TinyAsrFile> =
        model(id)?.let { listOf(it.file, vadFile, paraFile) } ?: emptyList()

    fun isModelId(id: String): Boolean = model(id) != null
}
