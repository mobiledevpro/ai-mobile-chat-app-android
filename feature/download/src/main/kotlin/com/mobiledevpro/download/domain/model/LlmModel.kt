package com.mobiledevpro.download.domain.model

/**
 * LLM files hosted on Hugging Face (https://huggingface.co/litert-community)
 *
 * Revisions are pinned to a commit, so [sizeBytes] always matches the downloaded file
 * and is used to verify it.
 *
 * Created on Dec 16, 2026.
 *
 */
enum class LlmModel(
    val displayName: String,
    val repoId: String,
    val revision: String,
    val remoteFileName: String,
    val localFileName: String,
    val sizeBytes: Long
) {
    // Light model for low-end devices
    GEMMA_3_1B(
        displayName = "Gemma 3 1B",
        repoId = "litert-community/Gemma3-1B-IT",
        revision = "a9bd85643f05cdb1e5cd5af7ba4e74b0e8210ca0",
        remoteFileName = "Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm",
        localFileName = "Gemma3-1B-IT_q4_ekv4096.litertlm",
        sizeBytes = 584_417_280L
    ),

    // Runs on CPU and GPU
    GEMMA_4_E2B(
        displayName = "Gemma 4 E2B",
        repoId = "litert-community/gemma-4-E2B-it-litert-lm",
        revision = "ee5aff3ceb300961612fa38b314dd4ff8dfabea0",
        remoteFileName = "gemma-4-E2B-it.litertlm",
        localFileName = "gemma-4-E2B-it.litertlm",
        sizeBytes = 2_481_831_936L
    ),

    // Runs on CPU and GPU, needs a high-end device
    GEMMA_4_E4B(
        displayName = "Gemma 4 E4B",
        repoId = "litert-community/gemma-4-E4B-it-litert-lm",
        revision = "80a37bb066c198b9464c839124b8541c33d5463f",
        remoteFileName = "gemma-4-E4B-it.litertlm",
        localFileName = "gemma-4-E4B-it.litertlm",
        sizeBytes = 3_486_040_064L
    );

    val downloadUrl: String
        get() = "https://huggingface.co/$repoId/resolve/$revision/$remoteFileName?download=true"
}
