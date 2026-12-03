//
// Created by Admin on 28/09/2024.
//
// Hardened per upstream PixelPilot #127 (most of these were reachable from radio input):
//  - packets stored at their own size, oversize ones refused (were truncated into a fixed buffer)
//  - RTP header length parsed from the packet (CSRC/extension/padding), short packets dropped
//  - decode into a fixed buffer sized for the longest Opus packet (was a stack VLA up to ~400 KB)
//  - the queue lock is NOT held while decoding: enqueueAudio() runs on the receive thread, which
//    also carries the video, and used to wait out every decode
//  - bounded queue (oldest dropped), cleared on stop
//  - stream guarded by its own mutex and nulled on close (no write-after-close, no double close)
//  - Opus decoder released with opus_decoder_destroy() (was `delete` on malloc'd memory), and a
//    restart no longer leaks the previous one
//

#include "AudioDecoder.h"
#include <android/log.h>

#define TAG "pixelpilot"

#define SAMPLE_RATE 48000
#define CHANNELS 1

AudioDecoder::AudioDecoder()
{
    initAudio();
}

AudioDecoder::~AudioDecoder()
{
    stopAudioProcessing();
    stopAudio();
    if (pOpusDecoder)
    {
        opus_decoder_destroy(pOpusDecoder);
        pOpusDecoder = nullptr;
    }
}

void AudioDecoder::enqueueAudio(const uint8_t* data, const std::size_t data_length)
{
    if (data == nullptr || data_length < 12 || data_length > kMaxPacketBytes) return;
    {
        std::lock_guard<std::mutex> lock(m_mtxQueue);
        if (m_audioQueue.size() >= kMaxQueuedPackets) m_audioQueue.pop_front();   // drop oldest
        m_audioQueue.emplace_back(data, data + data_length);
    }
    m_cvQueue.notify_one();
}

void AudioDecoder::processAudioQueue()
{
    while (true)
    {
        std::vector<uint8_t> pkt;
        {
            std::unique_lock<std::mutex> lock(m_mtxQueue);
            m_cvQueue.wait(lock, [this] { return !m_audioQueue.empty() || stopAudioFlag; });
            if (stopAudioFlag) break;
            pkt = std::move(m_audioQueue.front());
            m_audioQueue.pop_front();
        }
        onNewAudioData(pkt.data(), pkt.size());   // decode WITHOUT the queue lock
    }
}

void AudioDecoder::initAudio()
{
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "initAudio");
    // A start after a stop lands here while the old decode thread may still be running
    // (VideoPlayer::stop() closes the stream before nativeStopAudio); stop it before replacing
    // what it uses. nativeStartAudio restarts processing right after.
    stopAudioProcessing();

    int error = 0;
    if (pOpusDecoder)
    {
        opus_decoder_destroy(pOpusDecoder);
        pOpusDecoder = nullptr;
    }
    pOpusDecoder = opus_decoder_create(SAMPLE_RATE, CHANNELS, &error);
    if (error != OPUS_OK)
    {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "opus_decoder_create failed: %d", error);
        pOpusDecoder = nullptr;
    }

    std::lock_guard<std::mutex> lk(m_mtxStream);
    if (m_stream)
    {
        AAudioStream_requestStop(m_stream);
        AAudioStream_close(m_stream);
        m_stream = nullptr;
    }
    // Create a stream m_builder
    AAudio_createStreamBuilder(&m_builder);

    // Set the stream format
    AAudioStreamBuilder_setFormat(m_builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(m_builder, CHANNELS);   // Mono
    AAudioStreamBuilder_setSampleRate(m_builder, SAMPLE_RATE);

    AAudioStreamBuilder_setBufferCapacityInFrames(m_builder, BUFFER_CAPACITY_IN_FRAMES);

    // Open the stream
    if (AAudioStreamBuilder_openStream(m_builder, &m_stream) != AAUDIO_OK) m_stream = nullptr;
    // Clean up the m_builder
    AAudioStreamBuilder_delete(m_builder);
    m_builder = nullptr;

    if (m_stream) AAudioStream_requestStart(m_stream);

    isInit = true;
}

void AudioDecoder::stopAudio()
{
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "stopAudio");
    std::lock_guard<std::mutex> lk(m_mtxStream);
    if (m_stream)
    {
        AAudioStream_requestStop(m_stream);
        AAudioStream_close(m_stream);
        m_stream = nullptr;
    }
    isInit = false;
}

void AudioDecoder::onNewAudioData(const uint8_t* data, const std::size_t data_length)
{
    size_t off = 0, plen = 0;
    if (!rtpPayloadBounds(data, data_length, off, plen)) return;
    if (!pOpusDecoder) return;
    const uint8_t* opus_payload = data + off;

    // Decode into the fixed buffer sized for the longest packet Opus allows (120 ms).
    const int decoded_samples =
        opus_decode(pOpusDecoder, opus_payload, (opus_int32) plen, m_pcm, kMaxFrameSamples, 0);
    if (decoded_samples <= 0) return;   // malformed / unsupported packet

    std::lock_guard<std::mutex> lk(m_mtxStream);
    if (m_stream) AAudioStream_write(m_stream, m_pcm, decoded_samples, 200LL * 1000 * 1000);
}
