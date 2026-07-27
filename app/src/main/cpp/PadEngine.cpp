#include "PadEngine.h"
#include <algorithm>
#include <cmath>
#include <chrono>

bool PadEngine::loadMusic(const int16_t* pcm, int numFrames, int channels) {
    if (pcm == nullptr || numFrames <= 0) return false;

    // Lagu panjang/berat butuh alokasi vector yang gede (lihat catatan di MusicTrack
    // pada PadEngine.h). Kalau device gak punya memori cukup, std::vector::resize()
    // ngelempar std::bad_alloc/std::length_error -> kalau gak ditangkep di sini,
    // exception itu bakal nembus JNI boundary dan bikin seluruh aplikasi force close.
    // Makanya di-try/catch: gagal alokasi cuma bikin fungsi ini return false (lagu
    // lama yang lagi keputer, kalau ada, dibiarin gak keganggu), bukan crash total.
    try {
        MusicTrack track;
        track.totalFrames = numFrames;
        track.data.resize((size_t)numFrames * 2); // selalu disimpen stereo, mono di-duplikat ke L/R
        for (int i = 0; i < numFrames; i++) {
            int16_t l, r;
            if (channels <= 1) {
                l = r = pcm[i];
            } else {
                l = pcm[(size_t)i * channels + 0];
                r = pcm[(size_t)i * channels + 1];
            }
            track.data[(size_t)i * 2 + 0] = l;
            track.data[(size_t)i * 2 + 1] = r;
        }

        std::lock_guard<std::mutex> lock(musicMutex_);
        music_ = std::move(track);
        musicTotalFrames_.store(music_.totalFrames);
        musicPosition_.store(0);
        musicPlaying_.store(false);
        return true;
    } catch (const std::exception&) {
        return false;
    } catch (...) {
        return false;
    }
}

void PadEngine::playMusic() {
    musicPlaying_.store(true);
}

void PadEngine::stopMusic() {
    musicPlaying_.store(false);
}

void PadEngine::seekMusic(double seconds) {
    int64_t frame = (int64_t)(seconds * kMusicSampleRate);
    int64_t total = musicTotalFrames_.load();
    if (frame < 0) frame = 0;
    if (frame > total) frame = total;
    musicPosition_.store(frame);
}

double PadEngine::getMusicPositionSeconds() const {
    return (double)musicPosition_.load() / kMusicSampleRate;
}

double PadEngine::getMusicDurationSeconds() const {
    return (double)musicTotalFrames_.load() / kMusicSampleRate;
}

bool PadEngine::isMusicPlaying() const {
    return musicPlaying_.load();
}

void PadEngine::setKendangVolume(float v) {
    kendangVolume_.store(v);
}

void PadEngine::setMusicVolume(float v) {
    musicVolume_.store(v);
}

void PadEngine::startRecording() {
    std::lock_guard<std::mutex> lock(recordMutex_);
    recordBuffer_.clear();
    recording_.store(true);
}

std::vector<int16_t> PadEngine::stopRecording() {
    recording_.store(false);
    std::lock_guard<std::mutex> lock(recordMutex_);
    // Copy ke vector di sini aman -> ini dipanggil dari thread biasa (bukan audio
    // callback), jadi walau rekamannya panjang gak akan bikin audio glitch.
    std::vector<int16_t> result(recordBuffer_.begin(), recordBuffer_.end());
    recordBuffer_.clear();
    return result;
}

int PadEngine::indexOf(int preset, int pad) const {
    if (preset < 1 || preset > kMaxPresets || pad < 1 || pad > kMaxPads) return -1;
    return (preset - 1) * kMaxPads + (pad - 1);
}

bool PadEngine::openStream() {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
           ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
           ->setSharingMode(oboe::SharingMode::Exclusive)
           ->setFormat(oboe::AudioFormat::Float)
           ->setChannelCount(oboe::ChannelCount::Stereo)
           ->setSampleRate(48000)
           ->setCallback(this);

    // Coba sekali lagi (dengan jeda singkat) sebelum nyerah ke mode Shared.
    // Kenapa: kalau app baru aja ditutup terus dibuka lagi cepet, jalur audio
    // Exclusive dari sesi sebelumnya kadang belum sempurna dilepas sama sistem
    // Android (butuh puluhan ms). Percobaan PERTAMA bisa gagal gara-gara itu,
    // padahal beberapa saat kemudian jalurnya udah kosong lagi. Tanpa retry ini,
    // kegagalan sesaat itu langsung bikin turun ke mode Shared (lewat mixer
    // software biasa) -> itu sebabnya sebelumnya kerasa beda tiap buka ulang:
    // volume dikit lebih keras + delay dikit lebih kerasa, padahal cuma
    // beda jalur audio doang, bukan beda volume yang di-set aplikasi.
    oboe::Result result = builder.openStream(stream_);
    if (result != oboe::Result::OK) {
        std::this_thread::sleep_for(std::chrono::milliseconds(60));
        result = builder.openStream(stream_);
    }
    if (result != oboe::Result::OK) {
        // fallback kalau device gak support exclusive low-latency stream
        builder.setSharingMode(oboe::SharingMode::Shared);
        result = builder.openStream(stream_);
        if (result != oboe::Result::OK) return false;
    }
    stream_->requestStart();
    return true;
}

bool PadEngine::start() {
    if (stream_) return true; // stream udah kebuka -> gak perlu buka lagi (idempoten,
                               // aman dipanggil berkali-kali dari onResume tanpa efek samping)
    return openStream();
}

void PadEngine::stop() {
    // Kalau ada proses reconnect yang lagi jalan, tunggu beres dulu biar
    // gak balapan sama stream_ yang lagi kita reset di sini.
    if (restartThread_.joinable()) {
        restartThread_.join();
    }
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
}

void PadEngine::onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error) {
    // Ini yang biasa kepanggil pas mulai/berhenti screen recording: sistem
    // narik paksa stream low-latency eksklusif buat nge-route audio ke
    // capture pipeline si recorder. Gak perlu ngapa-ngapain di sini selain
    // logging kalau perlu, actual recovery-nya ada di onErrorAfterClose.
    (void)stream;
    (void)error;
}

void PadEngine::onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) {
    (void)stream;
    (void)error;

    // Hindari numpuk banyak thread restart kalau errornya beruntun.
    bool expected = false;
    if (!restarting_.compare_exchange_strong(expected, true)) return;

    // Buka stream baru di thread terpisah (bukan di audio callback thread)
    // biar gak nge-block dan recovery-nya cepet -- ini yang bikin delay
    // ilang begitu sistem selesai reroute audio buat screen recording.
    if (restartThread_.joinable()) restartThread_.join();
    restartThread_ = std::thread([this]() {
        // stream_ lama udah invalid & closed oleh Oboe sebelum callback ini,
        // jadi aman langsung buka yang baru menggantikannya.
        openStream();
        restarting_.store(false);
    });
}

void PadEngine::loadSample(int preset, int pad, const int16_t* pcm, int numFrames, int channels) {
    int idx = indexOf(preset, pad);
    if (idx < 0) return;

    SampleBuffer buf;
    buf.channels = channels;
    buf.data.resize((size_t)numFrames * channels);
    for (size_t i = 0; i < buf.data.size(); i++) {
        buf.data[i] = pcm[i] / 32768.0f;
    }

    std::lock_guard<std::mutex> lock(samplesMutex_);
    samples_[idx] = std::move(buf);
    // release: begitu ini kebaca true (acquire) di trigger()/audio thread, semua
    // tulisan ke samples_[idx] di atas dijamin udah kelihatan.
    sampleLoaded_[idx].store(true, std::memory_order_release);
}

void PadEngine::trigger(int preset, int pad) {
    int idx = indexOf(preset, pad);
    if (idx < 0) return;
    // Tolak cepet kalau emang belum ada sample di pad ini -> gak perlu nulis apa-apa
    // ke antrean. Baca lock-free, gak nunggu samplesMutex_ sama sekali.
    if (!sampleLoaded_[idx].load(std::memory_order_acquire)) return;

    // Wait-free: cuma nulis idx ke antrean, gak pernah nge-block nunggu lock apapun,
    // jadi ketukan cepet & berulang di UI thread gak akan pernah kesendat/telat nunggu
    // audio thread lagi sibuk nge-mix. Voice-nya sendiri baru diklaim belakangan oleh
    // audio thread pas narik antrean ini (lihat onAudioReady).
    //
    // PENTING soal urutan 2 baris di bawah (bug yang barusan diperbaiki): trigger()
    // cuma dipanggil dari 1 thread (UI thread Compose), jadi antrean ini single-writer
    // -> aman baca triggerWriteIdx_ dengan relaxed dulu (gak ada writer lain yang
    // bisa nyelip). Tapi PUBLISH-nya (nulis ulang triggerWriteIdx_ yang baru) HARUS
    // paling akhir, pakai release, dan HARUS setelah data pad-nya kelar ditulis ke
    // slot. Sebelumnya urutannya kebalik (index dinaikin duluan lewat fetch_add,
    // baru nulis data ke slot) -> di CPU ARM (semua HP Android), 2 store atomic ke
    // alamat BEDA kayak gini boleh "kelihatan" thread lain dalam urutan yang beda
    // dari urutan kode aslinya. Akibatnya audio thread kadang keburu liat index-nya
    // udah naik (ada ketukan baru) TAPI data pad di slot itu belom sempet ke-tulis,
    // jadi yang kebaca isi lama di slot itu (index pad lain / gak valid) -> ketukan
    // itu didiskip diam-diam. Itu sebabnya kedengeran kayak salah satu ketukan
    // "ketelan" pas mukul pad yang sama cepet berturut-turut (dobel/triple). Dengan
    // urutan yang benar (data ditulis dulu, index dipublish belakangan pakai
    // release, dibaca pake acquire di onAudioReady), audio thread dijamin selalu
    // liat data slot yang udah lengkap begitu dia liat index-nya udah naik.
    int writeIdx = triggerWriteIdx_.load(std::memory_order_relaxed);
    int slot = writeIdx % kTriggerQueueSize;
    triggerQueue_[slot].store(idx, std::memory_order_relaxed);
    triggerWriteIdx_.store(writeIdx + 1, std::memory_order_release);
}

oboe::DataCallbackResult PadEngine::onAudioReady(oboe::AudioStream *stream, void *audioData, int32_t numFrames) {
    float *out = static_cast<float*>(audioData);
    int outChannels = stream->getChannelCount();
    std::fill(out, out + (size_t)numFrames * outChannels, 0.0f);

    // try_lock, bukan lock_guard biasa: audio thread ini gak boleh sampe
    // keblokir nunggu loadSample() di thread lain. Kalau lagi kebentur (jarang -
    // cuma pas user lagi ganti sample), mending skip 1 buffer (senyap sekejap)
    // daripada nge-stall dan bikin delay ke seluruh playback (termasuk yang
    // kerekam layar). trigger() dari UI thread SUDAH GAK ikut lock ini lagi
    // (lihat trigger() - lock-free), jadi kontensi di sini sekarang cuma
    // kejadian pas loadSample(), bukan pas maen/mukul pad cepet-cepet.
    std::unique_lock<std::mutex> lock(samplesMutex_, std::try_to_lock);
    if (!lock.owns_lock()) return oboe::DataCallbackResult::Continue;

    // Tarik semua pemicu pad yang numpuk di antrean sejak buffer sebelumnya, lalu
    // klaim voice buat masing-masing di sini (di audio thread, sambil udah pegang
    // samplesMutex_ buat baca samples_ dengan aman). Logic milih voice sama persis
    // kayak sebelumnya (voice nganggur diprioritaskan, round-robin cuma fallback).
    {
        int writeSnapshot = triggerWriteIdx_.load(std::memory_order_acquire);
        int readIdx = triggerReadIdx_.load(std::memory_order_relaxed);
        // Kalau antrean sampai kepenuhan (ketukan numpuk lebih dari kTriggerQueueSize
        // dalam 1 buffer callback - praktis mustahil, tapi jaga-jaga), cuma proses
        // kTriggerQueueSize entri paling baru biar gak muter selamanya di sini.
        if (writeSnapshot - readIdx > kTriggerQueueSize) {
            readIdx = writeSnapshot - kTriggerQueueSize;
        }

        // BUG YANG BARU DIPERBAIKI: sebelum ini, kalau pad yang SAMA di-trigger 2x/3x
        // dalam SATU batch drain (dua ketukan cepat yang kebetulan jatuh dalam 1
        // periode buffer audio - beberapa milidetik), kode langsung reuse voice yang
        // SAMA berkali-kali (choke) di loop ini, SEBELUM loop mixing di bawah sempat
        // jalan sama sekali. Akibatnya voice itu di-reset position=0 lagi oleh
        // ketukan ke-2 sebelum ketukan pertama sempat ngeluarin satu frame pun ->
        // ketukan pertama itu 0% terdengar (bukan cuma kepotong/lemah, tapi benar-benar
        // hilang total), padahal choke-nya sendiri dimaksudkan buat ketukan beruntun
        // yang lebih renggang (antar callback berbeda), bukan dua ketukan yang jatuh
        // di batch yang sama persis. Ini yang bikin kedengeran "kadang ketukan sekian
        // nggak kepencet" pas dipukul dobel/triple SANGAT cepat di pad yang sama.
        //
        // Perbaikannya: choke/reuse voice HANYA kalau voice itu sudah aktif SEBELUM
        // batch drain ini dimulai (udah sempat render minimal 1 buffer sebelumnya,
        // aman dipotong). Voice yang baru saja di-assign DI DALAM batch drain yang
        // sama tidak boleh dipakai ulang lagi -> ketukan berikutnya dalam batch yang
        // sama wajib dapat voice lain (nganggur/round-robin), jadi tiap ketukan -
        // sedekat apapun jaraknya - dijamin dapat minimal satu buffer render penuh
        // sebelum (kalau perlu) dipotong oleh ketukan sesudahnya.
        std::array<bool, kMaxVoices> assignedThisBatch{};
        assignedThisBatch.fill(false);

        while (readIdx != writeSnapshot) {
            int slot = ((readIdx % kTriggerQueueSize) + kTriggerQueueSize) % kTriggerQueueSize;
            int idx = triggerQueue_[slot].load(std::memory_order_acquire);
            readIdx++;

            if (idx < 0 || (size_t)idx >= samples_.size() || samples_[idx].data.empty()) continue;

            // Kalau pad yang SAMA masih ada voice yang lagi bunyi DARI SEBELUM batch
            // ini, pakai ulang voice itu (choke/retrigger) -> roll yang agak renggang
            // (antar callback) kedengeran bersih satu-satu, gak numpuk/phase-cancel.
            // Voice yang assignedThisBatch (baru aja dikasih ke ketukan lain barusan,
            // DALAM callback yang sama) sengaja DILEWATIN walau buffer-nya sama, biar
            // gak "makan" ketukan yang belum sempat bunyi sama sekali (lihat catatan
            // di atas).
            int v = -1;
            for (int i = 0; i < kMaxVoices; i++) {
                if (!assignedThisBatch[i] && voices_[i].active.load() && voices_[i].buffer == &samples_[idx]) {
                    v = i;
                    break;
                }
            }
            if (v < 0) {
                for (int i = 0; i < kMaxVoices; i++) {
                    if (!assignedThisBatch[i] && !voices_[i].active.load()) {
                        v = i;
                        break;
                    }
                }
            }
            if (v < 0) {
                // Fallback round-robin: cari slot yang belum kepake batch ini juga,
                // biar 2 ketukan (pad sama atau beda) dalam batch yang sama gak saling timpa.
                for (int tries = 0; tries < kMaxVoices; tries++) {
                    int cand = nextVoice_.fetch_add(1) % kMaxVoices;
                    if (!assignedThisBatch[cand]) { v = cand; break; }
                }
                if (v < 0) v = nextVoice_.fetch_add(1) % kMaxVoices; // semua slot kepake -> curi salah satu
            }

            voices_[v].buffer = &samples_[idx];
            voices_[v].position = 0;
            voices_[v].active.store(true);
            assignedThisBatch[v] = true;
        }
        triggerReadIdx_.store(readIdx, std::memory_order_relaxed);
    }

    for (auto &v : voices_) {
        if (!v.active.load() || v.buffer == nullptr) continue;
        int srcChannels = v.buffer->channels;
        int totalFrames = (int)(v.buffer->data.size() / srcChannels);
        float kendangVol = kendangVolume_.load();

        for (int frame = 0; frame < numFrames; frame++) {
            if (v.position >= totalFrames) { v.active.store(false); break; }
            for (int ch = 0; ch < outChannels; ch++) {
                int srcCh = (srcChannels == 1) ? 0 : (ch % srcChannels);
                out[frame * outChannels + ch] += v.buffer->data[(size_t)v.position * srcChannels + srcCh] * kendangVol;
            }
            v.position++;
        }
    }

    // Mix track musik (kalau lagi play) tepat di sini -> sebelum clamp & sebelum
    // capture rekaman, jadi lagu otomatis ikut ke-record bareng pukulan kendang,
    // persis kayak yang kedengeran. try_lock juga di sini biar loadMusic() (bisa
    // makan waktu, filenya bisa gede) gak pernah nge-block audio thread.
    if (musicPlaying_.load()) {
        std::unique_lock<std::mutex> mlock(musicMutex_, std::try_to_lock);
        if (mlock.owns_lock() && !music_.data.empty()) {
            float musicVol = musicVolume_.load();
            int64_t pos = musicPosition_.load();
            int64_t totalFrames = music_.totalFrames;
            for (int frame = 0; frame < numFrames; frame++) {
                if (pos >= totalFrames) {
                    musicPlaying_.store(false); // lagu abis -> auto-stop
                    break;
                }
                for (int ch = 0; ch < outChannels; ch++) {
                    int srcCh = ch % 2; // music_ selalu stereo
                    float sample = music_.data[(size_t)pos * 2 + srcCh] / 32768.0f;
                    out[frame * outChannels + ch] += sample * musicVol;
                }
                pos++;
            }
            musicPosition_.store(pos);
        }
    }

    // soft clamp biar gak crackling kalau beberapa pad numpuk
    for (int i = 0; i < numFrames * outChannels; i++) {
        out[i] = std::max(-1.0f, std::min(1.0f, out[i]));
    }

    // Kalau lagi rekam: tangkep persis buffer yang barusan di-mix di atas (post-clamp),
    // jadi hasil rekaman = persis apa yang kedengeran. try_lock supaya recording gak
    // pernah bikin audio thread nge-stall; kalau kebentur, buffer ini cuma dilewatin
    // (jarang banget kejadian, gak kedengeran di hasil akhir).
    if (recording_.load()) {
        std::unique_lock<std::mutex> recLock(recordMutex_, std::try_to_lock);
        if (recLock.owns_lock()) {
            // push_back ke deque, BUKAN resize+index ke vector: deque nambah data
            // per-chunk dan gak pernah realloc+copy seluruh histori rekaman, jadi
            // biaya per buffer tetep konstan walau rekamannya udah jalan lama.
            size_t samplesThisBuffer = (size_t)numFrames * outChannels;
            for (size_t i = 0; i < samplesThisBuffer; i++) {
                recordBuffer_.push_back((int16_t)std::lround(out[i] * 32767.0f));
            }
        }
    }

    return oboe::DataCallbackResult::Continue;
}
