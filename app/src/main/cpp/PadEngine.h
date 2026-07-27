#pragma once
#include <oboe/Oboe.h>
#include <array>
#include <vector>
#include <deque>
#include <mutex>
#include <atomic>
#include <thread>
#include <cstdint>

struct SampleBuffer {
    std::vector<float> data; // interleaved, normalized -1..1
    int channels = 1;
};

// Mixer polyphonic (24 voice) yang jalan langsung di audio callback, jadi ketukan
// pad langsung "nyalain" voice tanpa lewat scheduling tambahan. Voice yang lagi
// nganggur diprioritaskan, jadi sample panjang yang masih jalan gak gampang kepotong.
class PadEngine : public oboe::AudioStreamCallback {
public:
    bool start();
    void stop();
    // Dipakai buat cek dari luar (native-lib) sebelum app dipause/di-background:
    // kalau lagi rekam, jangan tutup stream-nya (lebih penting jaga rekaman gak
    // keputus daripada ngalah ke app lain yang minta jalur audio exclusive).
    bool isRecording() const { return recording_.load(); }

    void loadSample(int preset, int pad, const int16_t* pcm, int numFrames, int channels);
    void trigger(int preset, int pad);

    // Player lagu (musik latar terpisah dari pad, satu track mono/stereo yang
    // dimix bareng suara pad). PCM yang masuk ke sini diasumsikan udah 48kHz
    // (resample-nya dilakuin di sisi Kotlin, sama kayak sample pad).
    // Return false kalau gagal (mis. alokasi memori gagal buat lagu yang kepanjangan/berat) -
    // di kasus itu track lama (kalau ada) dibiarin apa adanya, BUKAN crash aplikasi.
    bool loadMusic(const int16_t* pcm, int numFrames, int channels);
    void playMusic();
    void stopMusic(); // "stop" di sini = pause -> posisi kesimpen, bukan balik ke 0
    void seekMusic(double seconds);
    double getMusicPositionSeconds() const;
    double getMusicDurationSeconds() const;
    bool isMusicPlaying() const;

    // Volume global: kendangVolume buat semua voice pad, musicVolume buat track lagu.
    // Dipisah biar user bisa nurunin lagu kalau kekerasan tanpa ngurangin pukulan kendang, atau sebaliknya.
    void setKendangVolume(float v);
    void setMusicVolume(float v);

    // Rekam mixdown pad (bukan mic!) -> nangkep persis apa yang keluar dari
    // onAudioReady setiap kali sebuah pad dibunyiin, jadi hasil rekaman sama
    // persis kayak yang kedengeran di speaker/headphone.
    void startRecording();
    std::vector<int16_t> stopRecording(); // stop + ambil semua sample yang kerekam (interleaved stereo)

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData, int32_t numFrames) override;

    // Dipanggil Oboe di audio thread pas stream mau ketutup gara-gara error
    // (mis. didisconnect paksa sama sistem karena ada yang mulai nge-capture
    // audio internal app, seperti screen recorder yang include suara app).
    void onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error) override;

    // Dipanggil Oboe setelah stream lama beneran ketutup. Di sinilah kita
    // reopen stream baru di thread terpisah biar audio thread asli gak
    // keblokir dan playback bisa pulih secepat mungkin tanpa lag menumpuk.
    void onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) override;

private:
    // Dinaikin dari 24 -> 32: pas banyak pad ramai ditekan BARENGAN (bukan cuma 1
    // pad di-roll), 24 slot lebih gampang penuh -> trigger baru kepaksa "nyuri"
    // slot yang lagi kepake pad lain (voices_ round-robin di onAudioReady). Nyuri
    // sendiri gak bikin bisu (assignedThisBatch di onAudioReady udah jamin tiap
    // trigger tetap dapet slot), tapi makin sering kejadian, makin sering juga
    // pad LAIN yang kepotong duluan gara-gara slotnya direbut -> kedengeran makin
    // "rame tapi berantakan". Kasih headroom lebih (32) biar situasi "semua pad
    // ramai dipukul" jarang sampe harus nyuri slot pad lain sama sekali.
    static constexpr int kMaxVoices = 32;
    static constexpr int kMaxPresets = 4;
    static constexpr int kMaxPads = 12;

    struct Voice {
        const SampleBuffer* buffer = nullptr;
        int position = 0;
        std::atomic<bool> active{false};
    };

    std::array<Voice, kMaxVoices> voices_;
    std::array<SampleBuffer, kMaxPresets * kMaxPads> samples_;
    std::mutex samplesMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<int> nextVoice_{0};

    // Flag lock-free per slot sample, di-set oleh loadSample() (release) dan dibaca
    // oleh trigger() (acquire) TANPA samplesMutex_ -> trigger() jadi bisa cepet nolak
    // pad yang belum ada suaranya tanpa perlu ngantri lock sama sekali.
    std::array<std::atomic<bool>, kMaxPresets * kMaxPads> sampleLoaded_{};

    // Antrean pemicu pad, lock-free (ring buffer pakai atomic index). trigger() DULU
    // langsung ambil samplesMutex_ buat klaim voice -> pas dipukul super cepat & rame
    // (banyak pad + 1 pad diketuk berulang), lock itu sering bentrok pas persis audio
    // callback lagi try_lock buat nge-mix, dan begitu bentrok audio callback-nya
    // nyerah & skip 1 buffer (senyap sekejap) -> itu sebabnya kedengeran kayak
    // pukulan "ketelan"/tersendat padahal ketukannya udah bener. Sekarang trigger()
    // cuma nulis ke antrean ini (gak pernah nunggu lock sama sekali, wait-free), dan
    // audio thread sendiri yang narik + klaim voice-nya pas udah pegang samplesMutex_
    // buat mixing -> gak ada lagi kontensi antara UI thread yang mukul pad cepet-cepet
    // sama audio thread real-time.
    static constexpr int kTriggerQueueSize = 256;
    std::array<std::atomic<int>, kTriggerQueueSize> triggerQueue_{};
    std::atomic<int> triggerWriteIdx_{0};
    std::atomic<int> triggerReadIdx_{0};
    std::atomic<bool> restarting_{false};
    std::thread restartThread_;
    std::atomic<float> kendangVolume_{1.0f};

    // Track musik: selalu disimpen interleaved STEREO (mono di-duplikat pas load)
    // biar mixing di audio callback gampang & gak perlu cek channel count tiap frame.
    struct MusicTrack {
        // int16 (bukan float): separo lebih hemat memori buat lagu yang panjang
        // (lagu 5 menit stereo ~ 57MB sbg int16, vs ~115MB kalau float). Ini yang
        // bikin loadMusic() gampang OOM di device dgn heap kecil kalau filenya besar.
        std::vector<int16_t> data; // interleaved stereo
        int totalFrames = 0;
    };
    static constexpr int kMusicSampleRate = 48000;
    MusicTrack music_;
    std::mutex musicMutex_;             // dipisah dari samplesMutex_ biar load lagu (bisa gede & lama) gak nge-block trigger pad
    std::atomic<int> musicTotalFrames_{0}; // duplikat lock-free dari music_.totalFrames, buat getDuration() tanpa perlu lock
    std::atomic<bool> musicPlaying_{false};
    std::atomic<int64_t> musicPosition_{0}; // posisi baca, dalam frame
    std::atomic<float> musicVolume_{1.0f};

    // Buffer rekaman: diisi di audio thread (onAudioReady), dibaca/direset dari
    // thread lain lewat startRecording()/stopRecording(). Gak ada batas durasi -
    // rekaman jalan terus sampe user tap stop (RAM kepake ~11.5MB per menit,
    // stereo 48kHz 16-bit -> jadi tanggung jawab user buat gak lupa stop).
    //
    // Sengaja deque, BUKAN vector: vector kalau kapasitasnya abis harus realloc +
    // copy SEMUA data lama ke memori baru. Buat rekaman panjang itu bisa jadi copy
    // puluhan MB, dan ini kejadian di dalam onAudioReady (real-time thread) -> bikin
    // callback telat, audio driver underrun, dan yang kedengeran adalah "buffer
    // terakhir keulang cepet" (persis kaya pad nempel/ngeloop). Deque nambah data
    // per-chunk tanpa pernah mindahin data lama, jadi push_back-nya konsisten murah.
    std::atomic<bool> recording_{false};
    std::mutex recordMutex_;
    std::deque<int16_t> recordBuffer_;

    int indexOf(int preset, int pad) const;
    bool openStream(); // logic buka stream, dipisah dari start() biar bisa dipanggil ulang
};
