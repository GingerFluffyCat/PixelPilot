//
// Created by BangDC on 28/09/2024.
//

#ifndef PIXELPILOT_AUDIODECODER_H
#define PIXELPILOT_AUDIODECODER_H
#include <aaudio/AAudio.h>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>
#include "libs/include/opus.h"

// Locates the payload of an RTP packet: the header is 12 bytes + 4 per CSRC + an optional
// extension, and the payload may end in padding. Returns false for anything malformed - these
// bytes come straight off the radio. (Port of upstream PixelPilot #127; the old code assumed a
// fixed 12-byte header and read past the end of short packets.)
inline bool rtpPayloadBounds(const uint8_t* d, size_t n, size_t& off, size_t& len)
{
    if (d == nullptr || n < 12) return false;
    size_t hdr = 12 + 4u * (d[0] & 0x0F);                       // CSRC count
    if (d[0] & 0x10)                                             // header extension
    {
        if (n < hdr + 4) return false;
        hdr += 4 + 4u * (size_t) ((d[hdr + 2] << 8) | d[hdr + 3]);
    }
    size_t end = n;
    if (d[0] & 0x20)                                             // padding: last byte = count
    {
        const size_t pad = d[n - 1];
        if (pad == 0 || pad > n) return false;
        end = n - pad;
    }
    if (hdr >= end) return false;
    off = hdr;
    len = end - hdr;
    return true;
}

class AudioDecoder
{
  public:
    AudioDecoder();
    ~AudioDecoder();

    // Audio buffer
    void initAudio();
    void enqueueAudio(const uint8_t* data, const std::size_t data_length);
    void startAudioProcessing()
    {
        stopAudioFlag = false;
        m_audioThread = std::thread(&AudioDecoder::processAudioQueue, this);
    }

    void stopAudioProcessing()
    {
        {
            std::lock_guard<std::mutex> lock(m_mtxQueue);
            stopAudioFlag = true;
        }
        m_cvQueue.notify_all();
        if (m_audioThread.joinable())
        {
            m_audioThread.join();
        }
        // Whatever is still queued is stale by the time audio restarts.
        std::lock_guard<std::mutex> lock(m_mtxQueue);
        m_audioQueue.clear();
    }
    void processAudioQueue();
    void stopAudio();
    bool isInit = false;

  private:
    void onNewAudioData(const uint8_t* data, const std::size_t data_length);

  private:
    const int BUFFER_CAPACITY_IN_FRAMES = 4096;
    // Bounded: at most ~1 s of 20 ms packets; when full the OLDEST is dropped. Unbounded, a
    // stalled audio sink would grow this without limit.
    static constexpr size_t kMaxQueuedPackets = 50;
    // Largest UDP payload the receiver can hand over; anything longer is refused, not truncated
    // (a cut Opus packet decodes to noise rather than failing).
    static constexpr size_t kMaxPacketBytes = 65507;
    // Longest Opus packet: 120 ms = 5760 samples per channel at 48 kHz.
    static constexpr int kMaxFrameSamples = 5760;

    std::deque<std::vector<uint8_t>> m_audioQueue;
    std::mutex                       m_mtxQueue;
    std::condition_variable          m_cvQueue;
    bool                             stopAudioFlag = false;
    std::thread                      m_audioThread;
    AAudioStreamBuilder*             m_builder    = nullptr;
    // The stream is opened/closed on the JNI thread and written on the decode thread: guarded,
    // and nulled on close so nothing writes to (or closes) a closed stream.
    std::mutex                       m_mtxStream;
    AAudioStream*                    m_stream     = nullptr;
    OpusDecoder*                     pOpusDecoder = nullptr;   // decode thread only, after init
    opus_int16                       m_pcm[kMaxFrameSamples * 2];   // decode buffer (no stack VLA)
};
#endif  // PIXELPILOT_AUDIODECODER_H
