package eu.kanade.tachiyomi.core.translate.provider.llm

/**
 * The instructions are the same for every page of a series and stay in the model's cache;
 * the text changes.
 */
internal data class LlmRequest(val instructions: String, val text: String)
