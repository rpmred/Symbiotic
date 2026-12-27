#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include "llama.h"

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace {

struct ModelFree {
  void operator()(llama_model *m) const { llama_model_free(m); }
};
struct ContextFree {
  void operator()(llama_context *c) const { llama_free(c); }
};
struct SamplerFree {
  void operator()(llama_sampler *s) const { llama_sampler_free(s); }
};
struct BatchFree {
  void operator()(llama_batch_ext *b) const { llama_batch_ext_free(b); }
};

using Context = std::unique_ptr<llama_context, ContextFree>;
using Sampler = std::unique_ptr<llama_sampler, SamplerFree>;
using Batch = std::unique_ptr<llama_batch_ext, BatchFree>;

struct Cancelled : std::runtime_error {
  Cancelled() : std::runtime_error("cancelled") {}
};

/** One request. It owns its context, so nothing carries over to the next request. */
struct Generation {
  const llama_vocab *vocab = nullptr;
  Context context;
  Batch batch;
  Sampler chain;
  Sampler grammar;
  const std::atomic<int32_t> *cancel = nullptr;
  std::vector<llama_token_data> candidates;
  llama_token last = LLAMA_TOKEN_NULL;
  int position = 0;
  int prompt_tokens = 0;
  int output_tokens = 0;
  int max_output = 0;
  bool stopped = false;
};

bool should_abort(void *data) {
  return static_cast<const std::atomic<int32_t> *>(data)->load(std::memory_order_relaxed) != 0;
}

std::string to_string(JNIEnv *env, jbyteArray bytes) {
  if (bytes == nullptr) return {};
  std::string out(env->GetArrayLength(bytes), '\0');
  env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()), reinterpret_cast<jbyte *>(out.data()));
  return out;
}

std::string element(JNIEnv *env, jobjectArray array, jsize i) {
  auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(array, i));
  std::string out = to_string(env, bytes);
  env->DeleteLocalRef(bytes);
  return out;
}

/** The buffer is a direct ByteBuffer that Kotlin writes a non-zero int into to cancel. */
const std::atomic<int32_t> *cancel_flag(JNIEnv *env, jobject buffer) {
  static_assert(sizeof(std::atomic<int32_t>) == sizeof(int32_t));
  return static_cast<const std::atomic<int32_t> *>(env->GetDirectBufferAddress(buffer));
}

template <typename Result, typename Body>
Result guarded(JNIEnv *env, Result on_error, Body body) {
  const char *type = "java/lang/IllegalStateException";
  std::string message;
  try {
    return body();
  } catch (const Cancelled &) {
    type = "java/util/concurrent/CancellationException";
    message = "The generation was cancelled";
  } catch (const std::bad_alloc &) {
    type = "java/lang/OutOfMemoryError";
    message = "llama.cpp could not allocate memory";
  } catch (const std::exception &e) {
    message = e.what();
  }
  env->ThrowNew(env->FindClass(type), message.c_str());
  return on_error;
}

std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool special) {
  std::vector<llama_token> tokens(text.size() + 8);
  int n = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), tokens.data(),
                         static_cast<int32_t>(tokens.size()), true, special);
  if (n < 0) throw std::runtime_error("The text could not be tokenized");
  tokens.resize(n);
  return tokens;
}

/** Feeds tokens in batches. With all_outputs every position yields an embedding, otherwise only the last yields logits. */
void process(llama_context *ctx, llama_batch_ext *batch, const std::vector<llama_token> &tokens, int start,
             bool all_outputs, const std::atomic<int32_t> *cancel) {
  const size_t limit = llama_n_batch(ctx);
  for (size_t offset = 0; offset < tokens.size(); offset += limit) {
    const size_t end = std::min(offset + limit, tokens.size());
    llama_batch_ext_clear(batch);
    for (size_t i = offset; i < end; i++) {
      const int index = llama_batch_ext_add_token(batch, 0, tokens[i]);
      if (index < 0) throw std::runtime_error("The token batch is full or invalid");
      const llama_pos pos = start + static_cast<llama_pos>(i);
      llama_batch_ext_set_pos(batch, index, &pos);
      if (all_outputs) {
        llama_batch_ext_set_output_embd(batch, index, true);
      } else {
        llama_batch_ext_set_output_logits(batch, index, i + 1 == tokens.size());
      }
    }
    const int status = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
    if (cancel->load(std::memory_order_relaxed) != 0) throw Cancelled();
    if (status != 0) throw std::runtime_error("llama.cpp failed to evaluate tokens, status " + std::to_string(status));
  }
}

Context create_context(llama_model *model, int context_tokens, int threads, const std::atomic<int32_t> *cancel, bool embeddings) {
  llama_context_params params = llama_context_default_params();
  params.n_ctx = context_tokens;
  params.n_batch = std::min(context_tokens, 512);
  params.n_ubatch = params.n_batch;
  params.n_seq_max = 1;
  params.n_threads = threads;
  params.n_threads_batch = threads;
  params.abort_callback = should_abort;
  params.abort_callback_data = const_cast<std::atomic<int32_t> *>(cancel);
  params.no_perf = true;
  if (embeddings) {
    // A pooled embedding needs the whole text in one physical batch.
    params.n_batch = context_tokens;
    params.n_ubatch = context_tokens;
    params.embeddings = true;
    params.pooling_type = LLAMA_POOLING_TYPE_MEAN;
  }
  Context context(llama_init_from_model(model, params));
  if (!context) throw std::bad_alloc();
  return context;
}

llama_token pick(Generation &g, bool constrained) {
  g.candidates.resize(llama_vocab_n_tokens(g.vocab));
  const float *logits = llama_get_logits_ith(g.context.get(), -1);
  if (logits == nullptr) throw std::runtime_error("The model produced no logits");
  for (size_t i = 0; i < g.candidates.size(); i++) g.candidates[i] = {static_cast<llama_token>(i), logits[i], 0.0f};
  llama_token_data_array list = {g.candidates.data(), g.candidates.size(), -1, false};
  if (constrained) llama_sampler_apply(g.grammar.get(), &list);
  llama_sampler_apply(g.chain.get(), &list);
  if (list.selected < 0 || !std::isfinite(list.data[list.selected].logit)) {
    throw std::runtime_error("No token satisfies the output schema");
  }
  return list.data[list.selected].id;
}

/** Checks the grammar against the chosen token first, because testing the whole vocabulary is slow. */
llama_token sample(Generation &g) {
  llama_token token = pick(g, false);
  if (g.grammar) {
    llama_token_data one = {token, 1.0f, 0.0f};
    llama_token_data_array single = {&one, 1, -1, false};
    llama_sampler_apply(g.grammar.get(), &single);
    if (!std::isfinite(one.logit)) token = pick(g, true);
  }
  return token;
}

void log_warnings(ggml_log_level level, const char *text, void *) {
  if (level < GGML_LOG_LEVEL_WARN) return;
#ifdef __ANDROID__
  __android_log_print(level == GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_ERROR, "symbiotic-llama", "%s", text);
#else
  fputs(text, stderr);
#endif
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
  llama_log_set(log_warnings, nullptr);
  llama_backend_init();
  return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_loadModel(JNIEnv *env, jobject, jbyteArray path) {
  return guarded<jlong>(env, 0, [&] {
    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    // Validating catches a damaged file here instead of as nonsense output later.
    params.check_tensors = true;
    llama_model *model = llama_model_load_from_file(to_string(env, path).c_str(), params);
    if (model == nullptr) throw std::runtime_error("llama.cpp could not load the model file");
    return reinterpret_cast<jlong>(model);
  });
}

JNIEXPORT void JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_freeModel(JNIEnv *, jobject, jlong model) {
  ModelFree()(reinterpret_cast<llama_model *>(model));
}

JNIEXPORT jlong JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_startGeneration(
    JNIEnv *env, jobject, jlong model_handle, jobjectArray roles, jobjectArray texts, jint context_tokens,
    jint max_output, jfloat temperature, jint top_k, jfloat top_p, jint seed, jbyteArray grammar, jint threads,
    jobject cancel) {
  return guarded<jlong>(env, 0, [&] {
    auto *model = reinterpret_cast<llama_model *>(model_handle);
    auto g = std::make_unique<Generation>();
    g->vocab = llama_model_get_vocab(model);
    g->cancel = cancel_flag(env, cancel);
    g->max_output = max_output;

    std::vector<std::string> storage;
    const jsize count = env->GetArrayLength(roles);
    storage.reserve(count * 2);
    std::vector<llama_chat_message> chat;
    size_t length = 256;
    for (jsize i = 0; i < count; i++) {
      storage.push_back(element(env, roles, i));
      storage.push_back(element(env, texts, i));
      chat.push_back({storage[i * 2].c_str(), storage[i * 2 + 1].c_str()});
      length += storage[i * 2 + 1].size() + 64;
    }
    const char *chat_template = llama_model_chat_template(model, nullptr);
    if (chat_template == nullptr) throw std::runtime_error("The model has no chat template");
    std::string prompt(length, '\0');
    int written = llama_chat_apply_template(chat_template, chat.data(), chat.size(), true, prompt.data(),
                                            static_cast<int32_t>(prompt.size()));
    if (written > static_cast<int>(prompt.size())) {
      prompt.resize(written);
      written = llama_chat_apply_template(chat_template, chat.data(), chat.size(), true, prompt.data(), written);
    }
    if (written < 0) throw std::runtime_error("llama.cpp does not support the model's chat template");
    prompt.resize(written);

    const std::vector<llama_token> tokens = tokenize(g->vocab, prompt, true);
    g->prompt_tokens = static_cast<int>(tokens.size());
    if (g->prompt_tokens + max_output > context_tokens) {
      throw std::runtime_error("The prompt needs " + std::to_string(g->prompt_tokens) + " tokens and the reply " +
                               std::to_string(max_output) + ", but the context holds " + std::to_string(context_tokens));
    }

    g->chain.reset(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    if (temperature <= 0.0f) {
      llama_sampler_chain_add(g->chain.get(), llama_sampler_init_greedy());
    } else {
      llama_sampler_chain_add(g->chain.get(), llama_sampler_init_top_k(top_k));
      llama_sampler_chain_add(g->chain.get(), llama_sampler_init_top_p(top_p, 1));
      llama_sampler_chain_add(g->chain.get(), llama_sampler_init_temp(temperature));
      llama_sampler_chain_add(g->chain.get(), llama_sampler_init_dist(static_cast<uint32_t>(seed)));
    }
    if (grammar != nullptr) {
      g->grammar.reset(llama_sampler_init_grammar(g->vocab, to_string(env, grammar).c_str(), "root"));
      if (!g->grammar) throw std::runtime_error("llama.cpp rejected the output grammar");
    }

    g->context = create_context(model, context_tokens, threads, g->cancel, false);
    g->batch.reset(llama_batch_ext_init(g->context.get()));
    process(g->context.get(), g->batch.get(), tokens, 0, false, g->cancel);
    g->position = g->prompt_tokens;
    return reinterpret_cast<jlong>(g.release());
  });
}

/** Returns the UTF-8 bytes of the next token, or null when the reply is complete. */
JNIEXPORT jbyteArray JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_nextToken(JNIEnv *env, jobject, jlong handle) {
  return guarded<jbyteArray>(env, nullptr, [&]() -> jbyteArray {
    auto &g = *reinterpret_cast<Generation *>(handle);
    if (g.stopped || g.output_tokens == g.max_output) return nullptr;
    if (g.output_tokens > 0) {
      // The last token is evaluated here, not after it was returned, so the final one costs nothing.
      process(g.context.get(), g.batch.get(), {g.last}, g.position++, false, g.cancel);
    }
    const llama_token token = sample(g);
    if (llama_vocab_is_eog(g.vocab, token)) {
      g.stopped = true;
      return nullptr;
    }
    llama_sampler_accept(g.chain.get(), token);
    if (g.grammar) llama_sampler_accept(g.grammar.get(), token);
    g.last = token;
    g.output_tokens++;
    char piece[256];
    const int size = llama_token_to_piece(g.vocab, token, piece, sizeof(piece), 0, false);
    if (size < 0) throw std::runtime_error("A token is too long");
    jbyteArray out = env->NewByteArray(size);
    if (out != nullptr) env->SetByteArrayRegion(out, 0, size, reinterpret_cast<jbyte *>(piece));
    return out;
  });
}

/** Returns prompt tokens, output tokens, and 1 if the model ended the reply itself. */
JNIEXPORT jintArray JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_generationStats(JNIEnv *env, jobject, jlong handle) {
  const auto &g = *reinterpret_cast<Generation *>(handle);
  const jint values[] = {g.prompt_tokens, g.output_tokens, g.stopped ? 1 : 0};
  jintArray out = env->NewIntArray(3);
  if (out != nullptr) env->SetIntArrayRegion(out, 0, 3, values);
  return out;
}

JNIEXPORT void JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_endGeneration(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<Generation *>(handle);
}

/** Returns a unit-length vector. */
JNIEXPORT jfloatArray JNICALL Java_ai_symbiotic_runtime_llamacpp_LlamaNative_embed(
    JNIEnv *env, jobject, jlong model_handle, jbyteArray text, jint max_tokens, jint threads, jobject cancel) {
  return guarded<jfloatArray>(env, nullptr, [&]() -> jfloatArray {
    auto *model = reinterpret_cast<llama_model *>(model_handle);
    const auto *flag = cancel_flag(env, cancel);
    const std::vector<llama_token> tokens = tokenize(llama_model_get_vocab(model), to_string(env, text), false);
    if (tokens.empty()) throw std::runtime_error("The text has no tokens");
    if (static_cast<int>(tokens.size()) > max_tokens) {
      throw std::runtime_error("The text needs " + std::to_string(tokens.size()) + " tokens, the limit is " + std::to_string(max_tokens));
    }
    Context context = create_context(model, static_cast<int>(tokens.size()), threads, flag, true);
    Batch batch(llama_batch_ext_init(context.get()));
    process(context.get(), batch.get(), tokens, 0, true, flag);
    const float *pooled = llama_get_embeddings_seq(context.get(), 0);
    if (pooled == nullptr) throw std::runtime_error("The model produced no embedding");
    std::vector<float> values(pooled, pooled + llama_model_n_embd_out(model));
    double norm = 0;
    for (float v : values) norm += static_cast<double>(v) * v;
    norm = std::sqrt(norm);
    if (norm > 0) {
      for (float &v : values) v = static_cast<float>(v / norm);
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(values.size()));
    if (out != nullptr) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(values.size()), values.data());
    return out;
  });
}

}  // extern "C"
