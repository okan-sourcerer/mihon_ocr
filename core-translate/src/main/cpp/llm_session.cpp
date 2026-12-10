#include <jni.h>
#include <android/log.h>
#include <llama.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr int32_t kBatchTokens = 256;
constexpr int32_t kPieceBufferSize = 128;
constexpr char kLogTag[] = "translate-llm";

struct Session {
    Session(
        llama_model * loadedModel,
        llama_context * loadedContext,
        llama_sampler * loadedSampler,
        llama_batch_ext * loadedBatch
    )
        : model(loadedModel),
          context(loadedContext),
          sampler(loadedSampler),
          batch(loadedBatch),
          cancelled(false) {}

    ~Session() {
        if (batch != nullptr) {
            llama_batch_ext_free(batch);
        }
        if (sampler != nullptr) {
            llama_sampler_free(sampler);
        }
        if (context != nullptr) {
            llama_free(context);
        }
        if (model != nullptr) {
            llama_model_free(model);
        }
    }

    llama_model * model;
    llama_context * context;
    llama_sampler * sampler;
    llama_batch_ext * batch;
    std::vector<llama_token> cachedInstructions;
    std::atomic<bool> cancelled;
};

void logCallback(enum ggml_log_level level, const char * text, void *) {
    if (level != GGML_LOG_LEVEL_WARN && level != GGML_LOG_LEVEL_ERROR) {
        return;
    }
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "%s", text);
}

bool abortCallback(void * data) {
    auto * session = static_cast<Session *>(data);
    return session != nullptr && session->cancelled.load();
}

bool fillBatch(llama_batch_ext * batch, const llama_token * tokens, int32_t count, llama_pos position, bool withLogits) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < count; ++i) {
        const int32_t index = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (index < 0) {
            return false;
        }
        const llama_pos tokenPosition = position + i;
        if (!llama_batch_ext_set_pos(batch, index, &tokenPosition)) {
            return false;
        }
    }
    return !withLogits || llama_batch_ext_set_output_logits(batch, count - 1, true);
}

bool appendPiece(const llama_vocab * vocab, llama_token token, std::string & output) {
    std::string piece(kPieceBufferSize, '\0');
    while (true) {
        const int32_t size = llama_token_to_piece(vocab, token, piece.data(), (int32_t) piece.size(), 0, false);
        if (size >= 0) {
            piece.resize(size);
            output.append(piece);
            return true;
        }
        if (size == INT32_MIN) {
            return false;
        }
        piece.resize(-size);
    }
}

std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text, bool addSpecial) {
    const int32_t count =
        -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, addSpecial, true);
    if (count <= 0) {
        return {};
    }
    std::vector<llama_token> tokens(count);
    if (llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), tokens.data(), count, addSpecial, true) < 0) {
        return {};
    }
    return tokens;
}

bool processTokens(
    Session * session,
    const std::vector<llama_token> & tokens,
    llama_pos & position,
    bool withLogits
) {
    for (int32_t offset = 0; offset < (int32_t) tokens.size(); offset += kBatchTokens) {
        if (session->cancelled.load()) {
            return false;
        }
        const int32_t count = std::min(kBatchTokens, (int32_t) tokens.size() - offset);
        const bool lastChunk = offset + count == (int32_t) tokens.size();
        if (!fillBatch(session->batch, tokens.data() + offset, count, position, lastChunk && withLogits)) {
            return false;
        }
        // A cancelled or failed llama_process may leave part of its batch in the cache;
        // cachedInstructions is only set after every chunk completes, so the next call clears it.
        if (llama_process(session->context, LLAMA_PROCESS_TYPE_DECODE, session->batch) != 0) {
            return false;
        }
        position += count;
    }
    return true;
}

std::string jbyteArrayToString(JNIEnv * env, jbyteArray array) {
    const jsize size = env->GetArrayLength(array);
    jbyte * bytes = env->GetByteArrayElements(array, nullptr);
    if (bytes == nullptr) {
        return {};
    }
    // JNI strings are modified UTF-8, so the text crosses as raw UTF-8 bytes.
    std::string result(reinterpret_cast<char *>(bytes), (size_t) size);
    env->ReleaseByteArrayElements(array, bytes, JNI_ABORT);
    return result;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_eu_kanade_tachiyomi_core_translate_provider_llm_LlmSession_nativeLoad(
    JNIEnv * env,
    jclass,
    jstring path,
    jint contextTokens,
    jint threads,
    jboolean repackWeights
) {
    static std::once_flag backendOnce;
    std::call_once(backendOnce, [] { llama_backend_init(); });
    llama_log_set(logCallback, nullptr);

    const char * pathChars = env->GetStringUTFChars(path, nullptr);
    if (pathChars == nullptr) {
        return 0;
    }
    llama_model_params modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0;
    modelParams.use_extra_bufts = repackWeights;
    llama_model * model = llama_model_load_from_file(pathChars, modelParams);
    env->ReleaseStringUTFChars(path, pathChars);
    if (model == nullptr) {
        return 0;
    }

    llama_context_params contextParams = llama_context_default_params();
    contextParams.n_ctx = (uint32_t) contextTokens;
    contextParams.n_batch = kBatchTokens;
    contextParams.n_ubatch = kBatchTokens;
    contextParams.n_threads = threads;
    contextParams.n_threads_batch = threads;
    // A prompt and its answer normally fit the sliding window, so the full-size cache is wasted memory.
    contextParams.swa_full = false;
    llama_context * context = llama_init_from_model(model, contextParams);
    if (context == nullptr) {
        llama_model_free(model);
        return 0;
    }

    llama_sampler_chain_params samplerParams = llama_sampler_chain_default_params();
    llama_sampler * sampler = llama_sampler_chain_init(samplerParams);
    if (sampler == nullptr) {
        llama_free(context);
        llama_model_free(model);
        return 0;
    }
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    llama_batch_ext * batch = llama_batch_ext_init(context);
    if (batch == nullptr) {
        llama_sampler_free(sampler);
        llama_free(context);
        llama_model_free(model);
        return 0;
    }

    auto * session = new Session(model, context, sampler, batch);
    llama_set_abort_callback(context, abortCallback, session);
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_eu_kanade_tachiyomi_core_translate_provider_llm_LlmSession_nativeGenerate(
    JNIEnv * env,
    jclass,
    jlong handle,
    jbyteArray instructions,
    jbyteArray text,
    jint maxTokens
) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        return nullptr;
    }

    llama_sampler_reset(session->sampler);

    const std::string instructionText = jbyteArrayToString(env, instructions);
    const std::string textString = jbyteArrayToString(env, text);

    const llama_vocab * vocab = llama_model_get_vocab(session->model);
    const std::vector<llama_token> instructionTokens = tokenize(vocab, instructionText, true);
    const std::vector<llama_token> textTokens = tokenize(vocab, textString, false);
    if (instructionTokens.empty() || textTokens.empty() ||
        instructionTokens.size() + textTokens.size() + maxTokens > (int32_t) llama_n_ctx(session->context)) {
        return nullptr;
    }

    llama_memory_t memory = llama_get_memory(session->context);
    bool reuse = session->cachedInstructions == instructionTokens;
    if (reuse) {
        const int32_t count = (int32_t) instructionTokens.size();
        if (!llama_memory_seq_rm(memory, 0, count, -1) || llama_memory_seq_pos_min(memory, 0) > 0) {
            reuse = false;
        }
    }
    if (!reuse) {
        llama_memory_clear(memory, true);
        session->cachedInstructions.clear();
        llama_pos position = 0;
        if (!processTokens(session, instructionTokens, position, false)) {
            return nullptr;
        }
        session->cachedInstructions = instructionTokens;
    }

    llama_pos position = (llama_pos) instructionTokens.size();
    if (!processTokens(session, textTokens, position, true)) {
        return nullptr;
    }

    std::string output;
    for (int32_t generated = 0; generated < maxTokens; ++generated) {
        if (session->cancelled.load()) {
            return nullptr;
        }
        const llama_token token = llama_sampler_sample(session->sampler, session->context, -1);
        if (llama_vocab_is_eog(vocab, token)) {
            break;
        }
        if (!appendPiece(vocab, token, output)) {
            return nullptr;
        }
        if (!fillBatch(session->batch, &token, 1, position, true)) {
            return nullptr;
        }
        if (llama_process(session->context, LLAMA_PROCESS_TYPE_DECODE, session->batch) != 0) {
            return nullptr;
        }
        position += 1;
    }

    jbyteArray result = env->NewByteArray((jsize) output.size());
    if (result == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(result, 0, (jsize) output.size(), reinterpret_cast<const jbyte *>(output.data()));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_eu_kanade_tachiyomi_core_translate_provider_llm_LlmSession_nativeReset(
    JNIEnv *,
    jclass,
    jlong handle
) {
    if (auto * session = reinterpret_cast<Session *>(handle)) {
        session->cancelled.store(false);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_eu_kanade_tachiyomi_core_translate_provider_llm_LlmSession_nativeCancel(
    JNIEnv *,
    jclass,
    jlong handle
) {
    if (auto * session = reinterpret_cast<Session *>(handle)) {
        session->cancelled.store(true);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_eu_kanade_tachiyomi_core_translate_provider_llm_LlmSession_nativeFree(
    JNIEnv *,
    jclass,
    jlong handle
) {
    delete reinterpret_cast<Session *>(handle);
}
