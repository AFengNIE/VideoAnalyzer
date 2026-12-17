#include <errno.h>
#include <inttypes.h>
#include <stdio.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/pixdesc.h>
#include <libavutil/time.h>
#include <libswscale/swscale.h>

typedef struct Input {
    FILE *file;
    unsigned reads;
} Input;

typedef struct Output {
    struct SwsContext *scale;
    AVFrame *rgba;
    int64_t frames;
    int width;
    int height;
    enum AVPixelFormat format;
    uint32_t pixel_digest;
} Output;

static int read_input(void *opaque, uint8_t *buffer, int size) {
    Input *input = opaque;
    static const int chunks[] = {137, 1021, 4093};
    const int chunk = chunks[input->reads++ % 3];
    size_t count = fread(buffer, 1, size < chunk ? size : chunk, input->file);
    if (count) return (int)count;
    return ferror(input->file) ? AVERROR(EIO) : AVERROR_EOF;
}

static enum AVPixelFormat software_format(AVCodecContext *context,
                                          const enum AVPixelFormat *formats) {
    (void)context;
    for (; *formats != AV_PIX_FMT_NONE; ++formats) {
        const AVPixFmtDescriptor *descriptor = av_pix_fmt_desc_get(*formats);
        if (descriptor && !(descriptor->flags & AV_PIX_FMT_FLAG_HWACCEL)) return *formats;
    }
    return AV_PIX_FMT_NONE;
}

static int drain(AVCodecContext *decoder, AVFrame *frame, Output *output) {
    int result;
    while ((result = avcodec_receive_frame(decoder, frame)) == 0) {
        const AVPixFmtDescriptor *descriptor = av_pix_fmt_desc_get(frame->format);
        if (!descriptor || (descriptor->flags & AV_PIX_FMT_FLAG_HWACCEL) || frame->hw_frames_ctx) {
            return AVERROR(ENOSYS);
        }
        av_frame_unref(output->rgba);
        output->rgba->format = AV_PIX_FMT_RGBA;
        output->rgba->width = frame->width;
        output->rgba->height = frame->height;
        result = sws_scale_frame(output->scale, output->rgba, frame);
        if (result < 0) return result;
        for (int i = 0; i < 4; ++i) {
            output->pixel_digest = output->pixel_digest * 33u + output->rgba->data[0][i];
        }
        ++output->frames;
        output->width = frame->width;
        output->height = frame->height;
        output->format = frame->format;
        av_frame_unref(frame);
    }
    return result;
}

int main(int argc, char **argv) {
    if (argc != 2) {
        fprintf(stderr, "Usage: videoanalyzer-decode-probe <H.264 input>\n");
        return 2;
    }
    Input input = { .file = fopen(argv[1], "rb") };
    if (!input.file) {
        perror("open input");
        return 1;
    }
    AVFormatContext *format = avformat_alloc_context();
    uint8_t *buffer = av_malloc(32768);
    AVIOContext *io = buffer ? avio_alloc_context(buffer, 32768, 0, &input,
                                                read_input, NULL, NULL) : NULL;
    AVCodecContext *decoder = NULL;
    AVFrame *frame = av_frame_alloc();
    AVPacket *packet = av_packet_alloc();
    Output output = { .scale = sws_alloc_context(), .rgba = av_frame_alloc() };
    const char *operation = "allocate decoding resources";
    int result = AVERROR(ENOMEM);
    if (!format || !io || !frame || !packet || !output.scale || !output.rgba) goto done;

    format->pb = io;
    format->flags |= AVFMT_FLAG_CUSTOM_IO;
    operation = "probe input from bytes";
    if ((result = avformat_open_input(&format, NULL, NULL, NULL)) < 0) goto done;
    operation = "discover video stream";
    if ((result = avformat_find_stream_info(format, NULL)) < 0) goto done;
    const int video = av_find_best_stream(format, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    if ((result = video) < 0) goto done;
    AVStream *stream = format->streams[video];
    operation = "select the H.264 software decoder";
    const AVCodec *codec = avcodec_find_decoder_by_name("h264");
    if (!codec || stream->codecpar->codec_id != AV_CODEC_ID_H264) {
        result = AVERROR_DECODER_NOT_FOUND;
        goto done;
    }
    decoder = avcodec_alloc_context3(codec);
    if (!decoder) { result = AVERROR(ENOMEM); goto done; }
    if ((result = avcodec_parameters_to_context(decoder, stream->codecpar)) < 0) goto done;
    decoder->get_format = software_format;
    if ((result = avcodec_open2(decoder, codec, NULL)) < 0) goto done;

    const int64_t start = av_gettime_relative();
    operation = "read and decode video";
    while ((result = av_read_frame(format, packet)) >= 0) {
        if (packet->stream_index == video) {
            result = avcodec_send_packet(decoder, packet);
            if (result < 0) goto done;
            result = drain(decoder, frame, &output);
            if (result != AVERROR(EAGAIN) && result < 0) goto done;
        }
        av_packet_unref(packet);
    }
    if (result != AVERROR_EOF) goto done;
    operation = "drain delayed video frames";
    if ((result = avcodec_send_packet(decoder, NULL)) < 0) goto done;
    if ((result = drain(decoder, frame, &output)) != AVERROR_EOF) goto done;
    if (!output.frames) { result = AVERROR_INVALIDDATA; goto done; }

    AVRational fps = av_guess_frame_rate(format, stream, NULL);
    printf("ffmpeg=%s demuxer=%s decoder=%s path=cpu frames=%" PRId64
           " size=%dx%d pixel_format=%s nominal_fps=%d/%d"
           " decode_convert_fps=%.2f rgba_digest=%08" PRIx32 " io_reads=%u\n",
           av_version_info(), format->iformat->name, decoder->codec->name, output.frames,
           output.width, output.height, av_get_pix_fmt_name(output.format), fps.num, fps.den,
           output.frames * 1000000.0 / (av_gettime_relative() - start + 1),
           output.pixel_digest, input.reads);
    result = 0;

done:
    if (result < 0) fprintf(stderr, "%s: %s\n", operation, av_err2str(result));
    av_packet_free(&packet);
    av_frame_free(&frame);
    av_frame_free(&output.rgba);
    sws_freeContext(output.scale);
    avcodec_free_context(&decoder);
    avformat_close_input(&format);
    if (io) {
        av_freep(&io->buffer);
        avio_context_free(&io);
    } else {
        av_free(buffer);
    }
    fclose(input.file);
    return result == 0 ? 0 : 1;
}
