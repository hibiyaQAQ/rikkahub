package me.rerere.rikkahub.ui.pages.imggen

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.ImgGenPromptPreset
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageEditWithUrlParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.OpenAIProvider
import me.rerere.ai.ui.ImageModeration
import me.rerere.ai.ui.ImageQuality
import me.rerere.ai.ui.ImageSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

@Serializable
data class GeneratedImage(
    val id: Int,
    val prompt: String,
    val filePath: String,
    val timestamp: Long,
    val model: String,
    val error: String? = null,
)

data class BatchProgress(
    val total: Int = 0,
    val succeeded: Int = 0,
    val failed: Int = 0,
    val errors: List<String> = emptyList()
) {
    val inProgress: Int get() = total - succeeded - failed
}

private sealed interface ConcurrentResult {
    data class Success(val item: ImageGenerationItem) : ConcurrentResult
    data class Failure(val message: String) : ConcurrentResult
}

private fun GenMediaEntity.toGeneratedImage(filesManager: FilesManager): GeneratedImage {
    val imagesDir = filesManager.getImagesDir()
    val fullPath = File(imagesDir, this.path.removePrefix("images/")).absolutePath

    return GeneratedImage(
        id = this.id,
        prompt = this.prompt,
        filePath = fullPath,
        timestamp = this.createAt,
        model = this.modelId
    )
}

class ImgGenVM(
    context: Application,
    val settingsStore: SettingsStore,
    val providerManager: ProviderManager,
    val genMediaRepository: GenMediaRepository,
    private val filesManager: FilesManager,
) : AndroidViewModel(context) {
    private val _prompt = MutableStateFlow("")
    val prompt: StateFlow<String> = _prompt

    private val _numberOfImages = MutableStateFlow(1)
    val numberOfImages: StateFlow<Int> = _numberOfImages

    private val _imageSize = MutableStateFlow(ImageSize.SQUARE_1024)
    val imageSize: StateFlow<ImageSize> = _imageSize

    private val _imageQuality = MutableStateFlow(ImageQuality.AUTO)
    val imageQuality: StateFlow<ImageQuality> = _imageQuality

    private val _imageModeration = MutableStateFlow(ImageModeration.AUTO)
    val imageModeration: StateFlow<ImageModeration> = _imageModeration

    // baseUrl 非空时使用这里的自定义 OpenAI 兼容接口
    private val _customApiBaseUrl = MutableStateFlow("")
    val customApiBaseUrl: StateFlow<String> = _customApiBaseUrl

    private val _customApiKey = MutableStateFlow("")
    val customApiKey: StateFlow<String> = _customApiKey

    private val _customModelId = MutableStateFlow("gpt-image-2")
    val customModelId: StateFlow<String> = _customModelId

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating
    private var cancelJob: Job? = null

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _currentGeneratedImages = MutableStateFlow<List<GeneratedImage>>(emptyList())
    val currentGeneratedImages: StateFlow<List<GeneratedImage>> = _currentGeneratedImages

    // 本地参考图路径
    private val _referenceImages = MutableStateFlow<List<String>>(emptyList())
    val referenceImages: StateFlow<List<String>> = _referenceImages

    // 远程参考图 URL
    private val _referenceImageUrls = MutableStateFlow<List<String>>(emptyList())
    val referenceImageUrls: StateFlow<List<String>> = _referenceImageUrls

    // URL 参考图编辑专用并发请求
    private val _concurrentEnabled = MutableStateFlow(false)
    val concurrentEnabled: StateFlow<Boolean> = _concurrentEnabled

    private val _concurrentCount = MutableStateFlow(4)
    val concurrentCount: StateFlow<Int> = _concurrentCount

    private val _batchProgress = MutableStateFlow<BatchProgress?>(null)
    val batchProgress: StateFlow<BatchProgress?> = _batchProgress

    init {
        viewModelScope.launch {
            settingsStore.settingsFlow.first { !it.init }.let { s ->
                _customApiBaseUrl.value = s.imgGenCustomBaseUrl
                _customApiKey.value = s.imgGenCustomApiKey
                _customModelId.value = s.imgGenCustomModelId.ifBlank { "gpt-image-2" }
                _concurrentEnabled.value = s.imgGenConcurrentEnabled
                _concurrentCount.value = s.imgGenConcurrentCount.coerceIn(1, 250)
            }
        }
    }

    val pager = Pager(
        config = PagingConfig(pageSize = 20, enablePlaceholders = false),
        pagingSourceFactory = { genMediaRepository.getAllMedia() }
    )
    val generatedImages: Flow<PagingData<GeneratedImage>> = pager.flow
        .map { pagingData ->
            pagingData.map { entity -> entity.toGeneratedImage(filesManager) }
        }
        .cachedIn(viewModelScope)

    fun updatePrompt(prompt: String) {
        _prompt.value = prompt
    }

    fun updateNumberOfImages(count: Int) {
        _numberOfImages.value = count.coerceIn(1, 4)
    }

    fun updateImageSize(size: ImageSize) {
        _imageSize.value = size
    }

    fun updateImageQuality(quality: ImageQuality) {
        _imageQuality.value = quality
    }

    fun updateImageModeration(moderation: ImageModeration) {
        _imageModeration.value = moderation
    }

    fun updateCustomApiBaseUrl(url: String) {
        _customApiBaseUrl.value = url
        viewModelScope.launch { settingsStore.update { it.copy(imgGenCustomBaseUrl = url) } }
    }

    fun updateCustomApiKey(key: String) {
        _customApiKey.value = key
        viewModelScope.launch { settingsStore.update { it.copy(imgGenCustomApiKey = key) } }
    }

    fun updateCustomModelId(modelId: String) {
        _customModelId.value = modelId
        viewModelScope.launch { settingsStore.update { it.copy(imgGenCustomModelId = modelId) } }
    }

    fun updateConcurrentEnabled(enabled: Boolean) {
        _concurrentEnabled.value = enabled
        viewModelScope.launch { settingsStore.update { it.copy(imgGenConcurrentEnabled = enabled) } }
    }

    fun updateConcurrentCount(count: Int) {
        val clamped = count.coerceIn(1, 250)
        _concurrentCount.value = clamped
        viewModelScope.launch { settingsStore.update { it.copy(imgGenConcurrentCount = clamped) } }
    }

    fun addReferenceImages(paths: List<String>) {
        _referenceImages.value = (_referenceImages.value + paths).distinct().take(MAX_REFERENCE_IMAGES)
    }

    fun removeReferenceImage(path: String) {
        _referenceImages.value = _referenceImages.value.filterNot { it == path }
        deleteReferenceFiles(listOf(path))
    }

    fun clearReferenceImages() {
        deleteReferenceFiles(_referenceImages.value)
        _referenceImages.value = emptyList()
    }

    fun addReferenceImageUrl(url: String) {
        if (url.isBlank()) return
        _referenceImageUrls.value = (_referenceImageUrls.value + url).distinct().take(MAX_REFERENCE_IMAGES)
    }

    fun removeReferenceImageUrl(url: String) {
        _referenceImageUrls.value = _referenceImageUrls.value.filterNot { it == url }
    }

    fun clearReferenceImageUrls() {
        _referenceImageUrls.value = emptyList()
    }

    fun clearError() {
        _error.value = null
    }

    fun startNewSession() {
        cancelJob?.cancel()
        clearReferenceImages()
        clearReferenceImageUrls()
        _prompt.value = ""
        _currentGeneratedImages.value = emptyList()
        _error.value = null
        _isGenerating.value = false
        _batchProgress.value = null
    }

    fun generateImage() {
        if (prompt.value.isBlank()) return
        cancelJob?.cancel()
        cancelJob = viewModelScope.launch {
            try {
                _isGenerating.value = true
                _error.value = null
                _currentGeneratedImages.value = emptyList()

                val settings = settingsStore.settingsFlow.first()
                val model = settings.findModelById(settings.imageGenerationModelId)
                    ?: throw IllegalStateException("No model selected")

                val provider = model.findProvider(settings.providers)
                    ?: throw IllegalStateException("Provider not found")

                val providerSetting = settings.providers.find { it.id == provider.id }
                    ?: throw IllegalStateException("Provider setting not found")

                val requestPrompt = _prompt.value
                val params = ImageGenerationParams(
                    model = model,
                    prompt = requestPrompt,
                    numOfImages = _numberOfImages.value,
                    size = _imageSize.value,
                    quality = _imageQuality.value,
                    moderation = _imageModeration.value,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies
                )

                val images = providerManager.getProviderByType(provider)
                    .generateImage(providerSetting, params)

                collectImageGeneration(
                    images = images,
                    prompt = requestPrompt,
                    modelName = model.displayName,
                )
            } catch (e: Exception) {
                if (e is CancellationException) return@launch
                Log.e(TAG, "Failed to generate image", e)
                _error.value = e.message ?: "Unknown error occurred"
            } finally {
                _isGenerating.value = false
            }
        }
    }

    fun editImage() {
        if (prompt.value.isBlank() || referenceImages.value.isEmpty()) return
        cancelJob?.cancel()
        cancelJob = viewModelScope.launch {
            try {
                _isGenerating.value = true
                _error.value = null
                _currentGeneratedImages.value = emptyList()

                val settings = settingsStore.settingsFlow.first()
                val model = settings.findModelById(settings.imageGenerationModelId)
                    ?: throw IllegalStateException("No model selected")

                val provider = model.findProvider(settings.providers)
                    ?: throw IllegalStateException("Provider not found")

                val providerSetting = settings.providers.find { it.id == provider.id }
                    ?: throw IllegalStateException("Provider setting not found")

                val requestPrompt = _prompt.value
                val sourceImages = _referenceImages.value
                val params = ImageEditParams(
                    model = model,
                    prompt = requestPrompt,
                    images = sourceImages,
                    numOfImages = _numberOfImages.value,
                    size = _imageSize.value,
                    quality = _imageQuality.value,
                    moderation = _imageModeration.value,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies
                )

                val images = providerManager.getProviderByType(provider)
                    .editImage(providerSetting, params)

                collectImageGeneration(
                    images = images,
                    prompt = requestPrompt,
                    modelName = model.displayName,
                    type = GenMediaEntity.TYPE_IMAGE_EDIT,
                    sourcePaths = sourceImages.joinToString("\n"),
                )
            } catch (e: Exception) {
                if (e is CancellationException) return@launch
                Log.e(TAG, "Failed to edit image", e)
                _error.value = e.message ?: "Unknown error occurred"
            } finally {
                _isGenerating.value = false
            }
        }
    }

    /** 使用 image_url JSON 请求编辑图片；自定义 Base URL 非空时优先使用自定义接口。 */
    fun editImageWithUrls() {
        if (prompt.value.isBlank() || referenceImageUrls.value.isEmpty()) return
        cancelJob?.cancel()
        cancelJob = viewModelScope.launch {
            try {
                _isGenerating.value = true
                _error.value = null
                _currentGeneratedImages.value = emptyList()

                val requestPrompt = _prompt.value
                val sourceUrls = _referenceImageUrls.value
                val customBaseUrl = _customApiBaseUrl.value.trimEnd('/')
                val useCustomApi = customBaseUrl.isNotBlank()

                val settings = settingsStore.settingsFlow.first()

                val (providerSetting, modelId, modelDisplayName) = if (useCustomApi) {
                    val apiKey = _customApiKey.value
                    val modelId = _customModelId.value.trim()
                    require(apiKey.isNotBlank()) { "使用自定义 Base URL 时必须填写 API Key" }
                    require(modelId.isNotBlank()) { "模型 ID 不能为空" }
                    Triple(
                        ProviderSetting.OpenAI(apiKey = apiKey, baseUrl = customBaseUrl),
                        modelId,
                        modelId
                    )
                } else {
                    val model = settings.findModelById(settings.imageGenerationModelId)
                        ?: throw IllegalStateException("No model selected")
                    val provider = model.findProvider(settings.providers)
                        ?: throw IllegalStateException("Provider not found for model")
                    val ps = settings.providers.find { it.id == provider.id }
                        ?: throw IllegalStateException("Provider setting not found")
                    require(ps is ProviderSetting.OpenAI) {
                        "URL 参考图编辑需要 OpenAI 兼容提供商，请选择 OpenAI 模型或填写自定义 API 设置。"
                    }
                    Triple(ps, model.modelId, model.displayName)
                }

                val params = ImageEditWithUrlParams(
                    modelId = modelId,
                    prompt = requestPrompt,
                    imageUrls = sourceUrls,
                    numOfImages = _numberOfImages.value,
                    size = _imageSize.value,
                    quality = _imageQuality.value,
                    moderation = _imageModeration.value,
                )

                val openAIProvider = providerManager.getProvider("openai") as OpenAIProvider
                val concurrentCount = if (_concurrentEnabled.value) _concurrentCount.value.coerceIn(1, 250) else 1
                _batchProgress.value = if (concurrentCount > 1) BatchProgress(total = concurrentCount) else null

                if (concurrentCount == 1) {
                    withTimeout(IMAGE_REQUEST_TIMEOUT_MS) {
                        collectImageGeneration(
                            images = openAIProvider.editImageWithUrls(providerSetting, params),
                            prompt = requestPrompt,
                            modelName = modelDisplayName,
                            type = GenMediaEntity.TYPE_IMAGE_EDIT,
                            sourcePaths = sourceUrls.joinToString("\n"),
                        )
                    }
                } else {
                    val resultFlows = (1..concurrentCount).map {
                        flow<ConcurrentResult> {
                            try {
                                withTimeout(IMAGE_REQUEST_TIMEOUT_MS) {
                                    openAIProvider.editImageWithUrls(providerSetting, params)
                                        .collect { emit(ConcurrentResult.Success(it)) }
                                }
                                _batchProgress.update { it?.copy(succeeded = it.succeeded + 1) }
                            } catch (e: TimeoutCancellationException) {
                                val msg = imageRequestTimeoutMessage()
                                emit(ConcurrentResult.Failure(msg))
                                _batchProgress.update { prog ->
                                    prog?.copy(failed = prog.failed + 1, errors = prog.errors + msg)
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                val msg = e.toImageRequestErrorMessage()
                                emit(ConcurrentResult.Failure(msg))
                                _batchProgress.update { prog ->
                                    prog?.copy(failed = prog.failed + 1, errors = prog.errors + msg)
                                }
                            }
                        }
                    }
                    collectConcurrentImageGeneration(
                        results = merge(*resultFlows.toTypedArray()),
                        prompt = requestPrompt,
                        modelName = modelDisplayName,
                        type = GenMediaEntity.TYPE_IMAGE_EDIT,
                        sourcePaths = sourceUrls.joinToString("\n"),
                    )
                }
            } catch (e: Exception) {
                if (e is TimeoutCancellationException) {
                    Log.e(TAG, "Image edit request timed out", e)
                    _error.value = imageRequestTimeoutMessage()
                    return@launch
                }
                if (e is CancellationException) return@launch
                Log.e(TAG, "Failed to edit image with URLs", e)
                _error.value = e.toImageRequestErrorMessage()
            } finally {
                _isGenerating.value = false
            }
        }
    }

    fun cancelGeneration() {
        cancelJob?.cancel()
    }

    @OptIn(ExperimentalUuidApi::class)
    fun savePromptPreset(name: String) {
        val preset = ImgGenPromptPreset(
            id = Uuid.random().toString(),
            name = name.ifBlank { _prompt.value.take(30).ifBlank { "Preset" } },
            prompt = _prompt.value,
            imageUrls = _referenceImageUrls.value,
            createdAt = System.currentTimeMillis()
        )
        viewModelScope.launch {
            settingsStore.update { s -> s.copy(imgGenPromptPresets = s.imgGenPromptPresets + preset) }
        }
    }

    fun loadPromptPreset(preset: ImgGenPromptPreset) {
        _prompt.value = preset.prompt
        _referenceImageUrls.value = preset.imageUrls
    }

    fun deletePromptPreset(presetId: String) {
        viewModelScope.launch {
            settingsStore.update { s ->
                s.copy(imgGenPromptPresets = s.imgGenPromptPresets.filterNot { it.id == presetId })
            }
        }
    }

    private suspend fun collectImageGeneration(
        images: Flow<ImageGenerationItem>,
        prompt: String,
        modelName: String,
        type: String = GenMediaEntity.TYPE_IMAGE_GENERATION,
        sourcePaths: String? = null,
    ) {
        val finalImages = mutableListOf<GeneratedImage>()
        var previewFile: File? = null
        var finalIndex = 0

        images.collect { item ->
            if (item.partial) {
                previewFile?.delete()
                val imageFile = saveImagePreview(
                    item = item,
                    modelName = modelName,
                    index = item.partialImageIndex ?: finalIndex,
                )
                previewFile = imageFile
                _currentGeneratedImages.value = finalImages + GeneratedImage(
                    id = 0,
                    prompt = prompt,
                    filePath = imageFile.absolutePath,
                    timestamp = System.currentTimeMillis(),
                    model = modelName
                )
            } else {
                previewFile?.delete()
                previewFile = null
                val imageFile = saveImageToStorage(
                    item = item,
                    prompt = prompt,
                    modelName = modelName,
                    index = finalIndex,
                    type = type,
                    sourcePaths = sourcePaths,
                )
                finalImages.add(
                    GeneratedImage(
                        id = 0,
                        prompt = prompt,
                        filePath = imageFile.absolutePath,
                        timestamp = System.currentTimeMillis(),
                        model = modelName
                    )
                )
                finalIndex++
                _currentGeneratedImages.value = finalImages.toList()
            }
        }
    }

    private suspend fun collectConcurrentImageGeneration(
        results: Flow<ConcurrentResult>,
        prompt: String,
        modelName: String,
        type: String = GenMediaEntity.TYPE_IMAGE_EDIT,
        sourcePaths: String? = null,
    ) {
        val finalImages = mutableListOf<GeneratedImage>()
        var finalIndex = 0

        results.collect { result ->
            when (result) {
                is ConcurrentResult.Success -> {
                    val item = result.item
                    if (item.partial) {
                        val imageFile = saveImagePreview(item, modelName, item.partialImageIndex ?: finalIndex)
                        _currentGeneratedImages.value = finalImages.toList() + GeneratedImage(
                            id = 0, prompt = prompt, filePath = imageFile.absolutePath,
                            timestamp = System.currentTimeMillis(), model = modelName
                        )
                        imageFile.deleteOnExit()
                    } else {
                        val imageFile = saveImageToStorage(item, prompt, modelName, finalIndex, type, sourcePaths)
                        finalImages.add(GeneratedImage(
                            id = 0, prompt = prompt, filePath = imageFile.absolutePath,
                            timestamp = System.currentTimeMillis(), model = modelName
                        ))
                        finalIndex++
                        _currentGeneratedImages.value = finalImages.toList()
                    }
                }
                is ConcurrentResult.Failure -> {
                    finalImages.add(GeneratedImage(
                        id = 0, prompt = prompt, filePath = "",
                        timestamp = System.currentTimeMillis(), model = modelName,
                        error = result.message
                    ))
                    _currentGeneratedImages.value = finalImages.toList()
                }
            }
        }
    }

    private fun saveImagePreview(
        item: ImageGenerationItem,
        modelName: String,
        index: Int,
    ): File {
        val timestamp = System.currentTimeMillis()
        val imageFile = File(getApplication<Application>().appTempFolder, "imggen_${timestamp}_${modelName}_$index.png")
        return filesManager.createImageFileFromBase64(item.data, imageFile.absolutePath)
    }

    private suspend fun saveImageToStorage(
        item: ImageGenerationItem,
        prompt: String,
        modelName: String,
        index: Int,
        type: String = GenMediaEntity.TYPE_IMAGE_GENERATION,
        sourcePaths: String? = null,
    ): File {
        val imagesDir = filesManager.getImagesDir()

        val timestamp = System.currentTimeMillis()
        val filename = "${timestamp}_${modelName}_$index.png"
        val imageFile = File(imagesDir, filename)

        val createdFile = filesManager.createImageFileFromBase64(item.data, imageFile.absolutePath)

        val relativePath = "images/${imageFile.name}"
        val entity = GenMediaEntity(
            path = relativePath,
            modelId = modelName,
            prompt = prompt,
            createAt = timestamp,
            type = type,
            sourcePaths = sourcePaths,
        )
        genMediaRepository.insertMedia(entity)

        return createdFile
    }

    fun deleteImage(image: GeneratedImage) {
        viewModelScope.launch {
            try {
                genMediaRepository.deleteMedia(image.id)
                val file = File(image.filePath)
                if (file.exists()) {
                    file.delete()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete image", e)
                _error.value = "Failed to delete image"
            }
        }
    }

    private fun deleteReferenceFiles(paths: List<String>) {
        viewModelScope.launch {
            paths.forEach { path ->
                val file = File(path)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "ImgGenVM"
        private const val MAX_REFERENCE_IMAGES = 16
        private const val IMAGE_REQUEST_TIMEOUT_MS = 20 * 60 * 1000L

        private fun imageRequestTimeoutMessage(): String {
            return "图片生成请求超时（${IMAGE_REQUEST_TIMEOUT_MS / 60_000} 分钟）"
        }

        private fun Throwable.toImageRequestErrorMessage(): String {
            val message = message ?: return "Unknown error"
            return if (message.contains("timeout", ignoreCase = true)) {
                imageRequestTimeoutMessage()
            } else {
                message
            }
        }
    }
}
