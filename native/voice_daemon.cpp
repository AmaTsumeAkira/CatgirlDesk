// Resident high-speed C++ Voice Engine for Pixel 4 AI Companion Hub
// Combines in-memory: Silero VAD + Streaming Chinese KWS ("小鱼小鱼") + SenseVoice ASR + 3D-Speaker Voiceprint
// Features:
//  - Zero-clip continuous wake+command ("小鱼小鱼，明天北京下雨吗" in one breath without cutting off)
//  - 1.5s circular ring buffer so even standalone KWS "wake" carries a 192-dim speaker embedding (strict mode blocks TV/strangers!)
//  - Real-time 192-dim L2-normalized speaker embedding on every ASR utterance (~15ms on SD855)
// Protocol: reads raw 16kHz int16 mono PCM on stdin; writes JSON lines on stdout.

#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

#include "sherpa-onnx/c-api/cxx-api.h"

namespace so = sherpa_onnx::cxx;

static std::string json_escape(const std::string &s) {
  std::string out;
  out.reserve(s.size() + 8);
  for (unsigned char c : s) {
    if (c == '"') out += "\\\"";
    else if (c == '\\') out += "\\\\";
    else if (c == '\n') out += "\\n";
    else if (c == '\r') out += "\\r";
    else if (c == '\t') out += "\\t";
    else if (c >= 0x20) out.push_back(static_cast<char>(c));
  }
  return out;
}

static std::string compute_emb_json(so::SpeakerEmbeddingExtractor *spk_ext,
                                    const float *samples, size_t n) {
  if (!spk_ext || !samples || n < 8000) return "[]";
  auto spk_s = spk_ext->CreateStream();
  spk_s.AcceptWaveform(16000, samples, static_cast<int32_t>(n));
  spk_s.InputFinished();
  if (!spk_ext->IsReady(&spk_s)) return "[]";
  auto emb = spk_ext->ComputeEmbedding(&spk_s);
  if (emb.empty()) return "[]";
  double norm = 0.0;
  for (float v : emb) norm += static_cast<double>(v) * v;
  norm = std::sqrt(norm);
  if (norm <= 1e-6) return "[]";
  std::string emb_json = "[";
  emb_json.reserve(emb.size() * 8 + 4);
  char nbuf[24];
  for (size_t i = 0; i < emb.size(); ++i) {
    if (i > 0) emb_json.push_back(',');
    std::snprintf(nbuf, sizeof(nbuf), "%.4f", static_cast<double>(emb[i]) / norm);
    emb_json += nbuf;
  }
  emb_json.push_back(']');
  return emb_json;
}

int main(int argc, char **argv) {
  if (argc < 5) {
    std::fprintf(stderr, "Usage: %s <vad.onnx> <kws_dir> <sensevoice.onnx> <sensevoice_tokens.txt> [speaker.onnx]\n", argv[0]);
    return 1;
  }
  std::string vad_model = argv[1];
  std::string kws_dir = argv[2];
  std::string sv_model = argv[3];
  std::string sv_tokens = argv[4];
  std::string spk_model = (argc >= 6) ? argv[5] : "";

  // 1. Silero VAD (resident, 629KB)
  so::VadModelConfig vad_cfg;
  vad_cfg.silero_vad.model = vad_model;
  vad_cfg.silero_vad.threshold = 0.48f;
  vad_cfg.silero_vad.min_silence_duration = 0.72f;
  vad_cfg.silero_vad.min_speech_duration = 0.22f;
  vad_cfg.silero_vad.window_size = 512;
  vad_cfg.silero_vad.max_speech_duration = 12.0f;
  vad_cfg.sample_rate = 16000;
  vad_cfg.num_threads = 1;
  vad_cfg.provider = "cpu";
  auto vad = so::VoiceActivityDetector::Create(vad_cfg, 30.0f);
  if (!vad.Get()) {
    std::fprintf(stderr, "[voice_daemon] Failed to init Silero VAD\n");
    return 2;
  }

  // 2. Streaming Chinese KWS (resident, ~4.8MB)
  so::KeywordSpotterConfig kws_cfg;
  kws_cfg.feat_config.sample_rate = 16000;
  kws_cfg.feat_config.feature_dim = 80;
  kws_cfg.model_config.transducer.encoder = kws_dir + "/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx";
  kws_cfg.model_config.transducer.decoder = kws_dir + "/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx";
  kws_cfg.model_config.transducer.joiner = kws_dir + "/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx";
  kws_cfg.model_config.tokens = kws_dir + "/tokens.txt";
  kws_cfg.model_config.num_threads = 2;
  kws_cfg.model_config.provider = "cpu";
  kws_cfg.keywords_score = 1.6f;
  kws_cfg.keywords_threshold = 0.28f;
  kws_cfg.keywords_buf =
      "x iǎo y ǘ x iǎo y ǘ :1.6 #0.28 @小鱼小鱼\n"
      "x iǎo y ú x iǎo y ú :1.6 #0.28 @小鱼小鱼\n"
      "x iǎo y ǚ x iǎo y ǚ :1.6 #0.28 @小鱼小鱼\n";
  auto kws = so::KeywordSpotter::Create(kws_cfg);
  if (!kws.Get()) {
    std::fprintf(stderr, "[voice_daemon] Failed to init KWS\n");
    return 3;
  }
  auto kws_stream = kws.CreateStream();

  // 3. Resident SenseVoice Offline ASR (hot in RAM!)
  so::OfflineRecognizerConfig asr_cfg;
  asr_cfg.feat_config.sample_rate = 16000;
  asr_cfg.feat_config.feature_dim = 80;
  asr_cfg.model_config.sense_voice.model = sv_model;
  asr_cfg.model_config.sense_voice.language = "zh";
  asr_cfg.model_config.sense_voice.use_itn = true;
  asr_cfg.model_config.tokens = sv_tokens;
  asr_cfg.model_config.num_threads = 4;
  asr_cfg.model_config.provider = "cpu";
  auto asr = so::OfflineRecognizer::Create(asr_cfg);
  if (!asr.Get()) {
    std::fprintf(stderr, "[voice_daemon] Failed to init SenseVoice ASR\n");
    return 4;
  }

  // 4. Optional Resident 3D-Speaker Voiceprint Extractor (~27MB, ~15ms per utterance)
  std::unique_ptr<so::SpeakerEmbeddingExtractor> spk_ext;
  int32_t spk_dim = 0;
  if (!spk_model.empty()) {
    so::SpeakerEmbeddingExtractorConfig spk_cfg;
    spk_cfg.model = spk_model;
    spk_cfg.num_threads = 2;
    spk_cfg.provider = "cpu";
    spk_cfg.debug = false;
    auto ext = so::SpeakerEmbeddingExtractor::Create(spk_cfg);
    if (ext.Get()) {
      spk_dim = ext.Dim();
      spk_ext = std::make_unique<so::SpeakerEmbeddingExtractor>(std::move(ext));
      std::fprintf(stderr, "[voice_daemon] 3D-Speaker loaded (dim=%d)\n", spk_dim);
    } else {
      std::fprintf(stderr, "[voice_daemon] Warning: failed to init speaker model %s\n", spk_model.c_str());
    }
  }

  std::printf("{\"event\":\"ready\",\"speaker_dim\":%d}\n", spk_dim);
  std::fflush(stdout);

  constexpr int kWin = 512;          // 32ms @ 16kHz
  constexpr size_t kRingCap = 24000; // 1.5s circular ring buffer for wake speaker verification
  std::vector<float> ring(kRingCap, 0.0f);
  size_t ring_pos = 0;
  size_t ring_filled = 0;
  std::vector<float> ring_linear(kRingCap);

  int16_t raw[kWin];
  float flt[kWin];
  bool prev_vad = false;
  auto last_wake = std::chrono::steady_clock::now() - std::chrono::seconds(10);

  bool pending_wake = false;
  std::string pending_kw;
  auto pending_wake_ts = std::chrono::steady_clock::now();
  int silent_frames_after_wake = 0;
  int speech_frames_after_wake = 0;

  while (std::fread(raw, sizeof(int16_t), kWin, stdin) == kWin) {
    double frame_sq = 0.0;
    for (int i = 0; i < kWin; ++i) {
      float v = (static_cast<float>(raw[i]) / 32768.0f) * 2.5f;
      if (v > 1.0f) v = 1.0f;
      else if (v < -1.0f) v = -1.0f;
      flt[i] = v;
      frame_sq += static_cast<double>(v) * v;
      ring[ring_pos] = v;
      ring_pos = (ring_pos + 1) % kRingCap;
      if (ring_filled < kRingCap) ring_filled++;
    }
    double frame_rms = std::sqrt(frame_sq / static_cast<double>(kWin));

    // A. Streaming KWS (<50ms wake detection!)
    kws_stream.AcceptWaveform(16000, flt, kWin);
    while (kws.IsReady(&kws_stream)) {
      kws.Decode(&kws_stream);
      auto kr = kws.GetResult(&kws_stream);
      if (!kr.keyword.empty()) {
        auto now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::milliseconds>(now - last_wake).count() > 900) {
          last_wake = now;
          pending_wake = true;
          pending_kw = kr.keyword;
          pending_wake_ts = now;
          silent_frames_after_wake = 0;
          speech_frames_after_wake = 0;
        }
        kws.Reset(&kws_stream);
      }
    }

    // B. Silero VAD speech boundary detection
    vad.AcceptWaveform(flt, kWin);
    bool cur_vad = vad.IsDetected();
    if (cur_vad && !prev_vad) {
      std::printf("{\"event\":\"vad_start\"}\n");
      std::fflush(stdout);
    }
    prev_vad = cur_vad;

    // B2. Resolve pending KWS wake (standalone wake with 1.5s speaker embedding vs continuous one-breath command)
    if (pending_wake) {
      auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now() - pending_wake_ts)
                            .count();
      if (frame_rms > 0.022) {
        speech_frames_after_wake++;
        silent_frames_after_wake = 0;
      } else {
        silent_frames_after_wake++;
      }

      if (elapsed_ms >= 420 && speech_frames_after_wake >= 10) {
        pending_wake = false;
        std::printf("{\"event\":\"wake_cmd_hint\",\"keyword\":\"%s\"}\n", json_escape(pending_kw).c_str());
        std::fflush(stdout);
      } else if (silent_frames_after_wake >= 11 || (elapsed_ms >= 480 && !cur_vad)) {
        pending_wake = false;
        std::string wake_emb = "[]";
        if (spk_ext && ring_filled >= 8000) {
          size_t start = (ring_filled < kRingCap) ? 0 : ring_pos;
          for (size_t i = 0; i < ring_filled; ++i) {
            ring_linear[i] = ring[(start + i) % kRingCap];
          }
          wake_emb = compute_emb_json(spk_ext.get(), ring_linear.data(), ring_filled);
        }
        std::printf("{\"event\":\"wake\",\"keyword\":\"%s\",\"emb\":%s}\n",
                    json_escape(pending_kw).c_str(), wake_emb.c_str());
        std::fflush(stdout);
      }
    }

    // C. Resident SenseVoice ASR + 3D-Speaker embedding on completed speech segment
    while (!vad.IsEmpty()) {
      auto seg = vad.Front();
      vad.Pop();
      if (seg.samples.size() < 4800) continue;
      double sum_sq = 0.0;
      for (float x : seg.samples) sum_sq += static_cast<double>(x) * x;
      double rms = std::sqrt(sum_sq / static_cast<double>(seg.samples.size()));
      if (rms < 0.014) continue;

      auto t0 = std::chrono::steady_clock::now();
      auto s = asr.CreateStream();
      s.AcceptWaveform(16000, seg.samples.data(), static_cast<int32_t>(seg.samples.size()));
      asr.Decode(&s);
      auto res = asr.GetResult(&s);
      auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();

      if (pending_wake && res.text.size() > 14) {
        pending_wake = false;
      }

      if (!res.text.empty()) {
        std::string emb_json = compute_emb_json(spk_ext.get(), seg.samples.data(), seg.samples.size());
        std::printf("{\"event\":\"asr\",\"text\":\"%s\",\"ms\":%lld,\"rms\":%.3f,\"emb\":%s}\n",
                    json_escape(res.text).c_str(), static_cast<long long>(ms), rms, emb_json.c_str());
        std::fflush(stdout);
      }
    }
  }
  return 0;
}
