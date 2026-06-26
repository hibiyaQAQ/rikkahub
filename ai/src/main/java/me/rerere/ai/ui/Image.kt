package me.rerere.ai.ui

import kotlinx.serialization.Serializable

@Serializable
data class ImageGenerationItem(
    val data: String,
    val mimeType: String,
    val partial: Boolean = false,
    val partialImageIndex: Int? = null,
)

@Serializable
enum class ImageSize(val sizeString: String) {
    // 标准尺寸
    SQUARE_1024("1024x1024"),
    LANDSCAPE_1536x1024("1536x1024"),
    PORTRAIT_1024x1536("1024x1536"),
    // 2K
    SQUARE_2048("2048x2048"),
    LANDSCAPE_2048x1152("2048x1152"),
    PORTRAIT_1152x2048("1152x2048"),
    // 4K
    LANDSCAPE_3840x2160("3840x2160"),
    PORTRAIT_2160x3840("2160x3840"),
    // 自动尺寸
    AUTO("auto"),
}

@Serializable
enum class ImageQuality(val apiValue: String) {
    AUTO("auto"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
}

@Serializable
enum class ImageModeration(val apiValue: String) {
    AUTO("auto"),
    LOW("low"),
}

@Deprecated("Use ImageSize instead")
@Serializable
enum class ImageAspectRatio {
    SQUARE,
    LANDSCAPE,
    PORTRAIT;

    fun toImageSize(): ImageSize = when (this) {
        SQUARE -> ImageSize.SQUARE_1024
        LANDSCAPE -> ImageSize.LANDSCAPE_1536x1024
        PORTRAIT -> ImageSize.PORTRAIT_1024x1536
    }
}
