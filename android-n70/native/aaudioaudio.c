/*
 * QEMU AAudio audio driver (built into libqemu-ngage.so by android-n70/native/build.sh:
 * the file is copied into audio/ and added to audio_ss there; qapi gains the backend via
 * native/patches/0002-qapi-audio-aaudio.patch).
 *
 * Playback only, modeled on audio/sdlaudio.c: mixeng's generic ring (audio_generic_*)
 * holds the samples; an AAudio data callback drains it into the stream, a QemuMutex
 * standing in for SDL's device lock. No capture, no volume callback (mixeng scales in
 * software). The probe must look familiar: AAudioStreamBuilder in WAL mode plays through
 * the same HAL the app's other audio uses.
 *
 * The boards wired into the app have no sound device yet - this backend is the Android
 * half of sound, ready for the DSP tone protocol work
 * (docs/devices/nokia-9210-rae3/bring-up.md, where it was written):
 * -audiodev aaudio is in the bundle args (make_bundle.py) so failures surface in qemu.log.
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

#include "qemu/osdep.h"
#include <aaudio/AAudio.h>
#include "qemu/module.h"
#include "qemu/error-report.h"
#include "qapi/error.h"
#include "qemu/audio.h"
#include "qemu/thread.h"
#include "qom/object.h"

#include "audio_int.h"

#define TYPE_AUDIO_AAUDIO "audio-aaudio"
OBJECT_DECLARE_SIMPLE_TYPE(AudioAAudio, AUDIO_AAUDIO)

static AudioBackendClass *audio_aaudio_parent_class;

struct AudioAAudio {
    AudioMixengBackend parent_obj;
};

typedef struct AAudioVoiceOut {
    HWVoiceOut hw;
    int exit;
    int initialized;
    AAudioStream *stream;
    QemuMutex lock;
} AAudioVoiceOut;

static int aaudio_to_audfmt(aaudio_format_t fmt, AudioFormat *out)
{
    switch (fmt) {
    case AAUDIO_FORMAT_PCM_I16:
        *out = AUDIO_FORMAT_S16;
        return 0;
    case AAUDIO_FORMAT_PCM_FLOAT:
        *out = AUDIO_FORMAT_F32;
        return 0;
    case AAUDIO_FORMAT_PCM_I32:
        *out = AUDIO_FORMAT_S32;
        return 0;
    default:
        return -1;
    }
}

static aaudio_data_callback_result_t aaudio_callback_out(AAudioStream *stream,
                                                         void *userData,
                                                         void *audioData,
                                                         int32_t numFrames)
{
    AAudioVoiceOut *aa = userData;
    HWVoiceOut *hw = &aa->hw;
    uint8_t *buf = audioData;
    int len = numFrames * hw->info.bytes_per_frame;

    (void)stream;
    qemu_mutex_lock(&aa->lock);
    if (!aa->exit) {
        while (hw->pending_emul && len) {
            size_t write_len, start;

            start = audio_ring_posb(hw->pos_emul, hw->pending_emul,
                                    hw->size_emul);
            assert(start < hw->size_emul);

            write_len = MIN(MIN(hw->pending_emul, (size_t)len),
                            hw->size_emul - start);

            memcpy(buf, hw->buf_emul + start, write_len);
            hw->pending_emul -= write_len;
            len -= write_len;
            buf += write_len;
        }
    }
    if (len) {
        audio_pcm_info_clear_buf(&hw->info, buf,
                                 len / hw->info.bytes_per_frame);
    }
    qemu_mutex_unlock(&aa->lock);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_close_out(AAudioVoiceOut *aa)
{
    if (aa->initialized) {
        qemu_mutex_lock(&aa->lock);
        aa->exit = 1;
        qemu_mutex_unlock(&aa->lock);
        aa->initialized = 0;
    }
    if (aa->stream) {
        AAudioStream_close(aa->stream);
        aa->stream = NULL;
    }
}

#define AAUDIO_WRAPPER_FUNC(name, ret_type, args_decl, args) \
    static ret_type glue(aaudio_, name)args_decl             \
    {                                                        \
        ret_type ret;                                        \
        AAudioVoiceOut *aa = (AAudioVoiceOut *)hw;           \
                                                           \
        qemu_mutex_lock(&aa->lock);                          \
        ret = glue(audio_generic_, name)args;                \
        qemu_mutex_unlock(&aa->lock);                        \
                                                           \
        return ret;                                          \
    }

AAUDIO_WRAPPER_FUNC(buffer_get_free, size_t, (HWVoiceOut *hw), (hw))
AAUDIO_WRAPPER_FUNC(get_buffer_out, void *, (HWVoiceOut *hw, size_t *size),
                    (hw, size))
AAUDIO_WRAPPER_FUNC(put_buffer_out, size_t,
                    (HWVoiceOut *hw, void *buf, size_t size), (hw, buf, size))
AAUDIO_WRAPPER_FUNC(write, size_t,
                    (HWVoiceOut *hw, void *buf, size_t size), (hw, buf, size))
#undef AAUDIO_WRAPPER_FUNC

static void aaudio_fini_out(HWVoiceOut *hw)
{
    aaudio_close_out((AAudioVoiceOut *)hw);
}

static int aaudio_init_out(HWVoiceOut *hw, struct audsettings *as)
{
    AAudioVoiceOut *aa = (AAudioVoiceOut *)hw;
    AAudioStreamBuilder *builder = NULL;
    struct audsettings obt_as;
    aaudio_result_t res;
    int32_t burst, channels;

    channels = as->nchannels;
    if (channels < 1) {
        channels = 1;
    } else if (channels > 2) {
        channels = 2;
    }

    qemu_mutex_init(&aa->lock);
    aa->exit = 0;
    aa->initialized = 0;
    aa->stream = NULL;

    res = AAudio_createStreamBuilder(&builder);
    if (res != AAUDIO_OK) {
        error_report("aaudio: createStreamBuilder failed: %d", res);
        return -1;
    }
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, channels);
    if (as->freq > 0) {
        AAudioStreamBuilder_setSampleRate(builder, as->freq);
    }
    AAudioStreamBuilder_setPerformanceMode(builder,
                                           AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder,
                                       AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setDataCallback(builder, aaudio_callback_out, aa);
    res = AAudioStreamBuilder_openStream(builder, &aa->stream);
    if (res != AAUDIO_OK) {
        /* exclusive mode is a hint many devices refuse: retry shared */
        AAudioStreamBuilder_setSharingMode(builder,
                                           AAUDIO_SHARING_MODE_SHARED);
        res = AAudioStreamBuilder_openStream(builder, &aa->stream);
        if (res != AAUDIO_OK) {
            error_report("aaudio: openStream failed: %d", res);
            AAudioStreamBuilder_delete(builder);
            return -1;
        }
    }
    AAudioStreamBuilder_delete(builder);

    burst = AAudioStream_getFramesPerBurst(aa->stream);
    if (burst > 0) {
        int32_t want = burst * 8;
        int32_t got = AAudioStream_setBufferSizeInFrames(aa->stream, want);
        hw->samples = got > 0 ? got : want;
    } else {
        hw->samples = 8192;
    }

    if (aaudio_to_audfmt(AAudioStream_getFormat(aa->stream),
                         &obt_as.fmt) < 0) {
        error_report("aaudio: unsupported stream format %d",
                     AAudioStream_getFormat(aa->stream));
        aaudio_close_out(aa);
        return -1;
    }
    obt_as.big_endian = false;
    obt_as.freq = AAudioStream_getSampleRate(aa->stream);
    obt_as.nchannels = AAudioStream_getChannelCount(aa->stream);

    audio_pcm_init_info(&hw->info, &obt_as);

    res = AAudioStream_requestStart(aa->stream);
    if (res != AAUDIO_OK) {
        error_report("aaudio: requestStart failed: %d", res);
        aaudio_close_out(aa);
        return -1;
    }

    aa->initialized = 1;
    return 0;
}

static void aaudio_enable_out(HWVoiceOut *hw, bool enable)
{
    AAudioVoiceOut *aa = (AAudioVoiceOut *)hw;

    if (!aa->stream) {
        return;
    }
    if (enable) {
        AAudioStream_requestStart(aa->stream);
    } else {
        AAudioStream_requestPause(aa->stream);
    }
}

static bool audio_aaudio_realize(AudioBackend *abe, Audiodev *dev, Error **errp)
{
    bool ret;

    fprintf(stderr, "qembian: aaudio realize enter\n");
    ret = audio_aaudio_parent_class->realize(abe, dev, errp);
    fprintf(stderr, "qembian: aaudio realize exit %d\n", ret);
    return ret;
}

static void audio_aaudio_class_init(ObjectClass *klass, const void *data)
{
    fprintf(stderr, "qembian: aaudio class_init enter\n");
    AudioBackendClass *b = AUDIO_BACKEND_CLASS(klass);
    AudioMixengBackendClass *k = AUDIO_MIXENG_BACKEND_CLASS(klass);

    audio_aaudio_parent_class =
        AUDIO_BACKEND_CLASS(object_class_get_parent(klass));

    b->realize = audio_aaudio_realize;
    k->max_voices_out = INT_MAX;
    k->max_voices_in = 0;
    k->voice_size_out = sizeof(AAudioVoiceOut);

    k->init_out = aaudio_init_out;
    k->fini_out = aaudio_fini_out;
    /* wrappers for the audio_generic_* ring functions, under the voice mutex */
    k->write = aaudio_write;
    k->buffer_get_free = aaudio_buffer_get_free;
    k->get_buffer_out = aaudio_get_buffer_out;
    k->put_buffer_out = aaudio_put_buffer_out;
    k->enable_out = aaudio_enable_out;
    fprintf(stderr, "qembian: aaudio class_init exit\n");
}

static const TypeInfo audio_types[] = {
    {
        .name = TYPE_AUDIO_AAUDIO,
        .parent = TYPE_AUDIO_MIXENG_BACKEND,
        .instance_size = sizeof(AudioAAudio),
        .class_init = audio_aaudio_class_init,
    },
};

module_obj(TYPE_AUDIO_AAUDIO);

/* Registered explicitly by ngage_android.c at QOM init (its module_init
   entry runs inside qemu_init_subsystems), not via the usual DEFINE_TYPES
   constructor: in the Android .so the audio backends' registration
   constructors do not fire (audio_be_new died on object_new("audio-aaudio");
   registering from JNI start instead died earlier, in
   target_info_qom_set_target, which walks the type table before QOM init
   and found the parent audio-mixeng-backend not there yet). The whole
   chain — audio-backend, audio-mixeng-backend, audio-aaudio — is
   registered by that one entry (patches/0004 for the first two); parents
   resolve lazily at first use. The flag keeps it a one-time registration. */
static bool qembian_aaudio_registered;

void qembian_aaudio_register(void)
{
    if (qembian_aaudio_registered) {
        return;
    }
    qembian_aaudio_registered = true;
    type_register_static_array(audio_types, ARRAY_SIZE(audio_types));
    fprintf(stderr, "qembian: registered %s audio backend type\n",
            TYPE_AUDIO_AAUDIO);
}
