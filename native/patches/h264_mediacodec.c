/**
 * FreeRDP: A Remote Desktop Protocol Implementation
 * H.264 Bitmap Compression - Android MediaCodec backend
 *
 * Copyright 2022 Ely Ronnen <elyronnen@gmail.com>
 *
 * Modified 2026 for the Rdp-Client thin client experiment:
 *  - requests low latency decoding (generic + vendor keys)
 *  - honours stride / slice-height / colour format reported by the decoder
 *    (TV box decoders usually output NV12 with aligned strides, not tight I420)
 *  - bounded waits instead of blocking forever on a buffering decoder
 *  - periodic timing statistics ("RdpPerf" lines in logcat)
 *  - logs which decoder was picked and what the server's SPS declares
 *  - experiment switches in BOXTORDP_H264FIX (TASARIM.md 6m): "size" configures the decoder at
 *    the real picture size instead of 320x240 + setParameters, "sps" declares in the SPS that
 *    frames are never reordered (h264_sps.h), "aud" ends every access unit with a delimiter;
 *    0.30: "amll" sends Amlogic's own low latency key, "nv12" asks for semi planar output,
 *    "sw" uses the software decoder, "probe" feeds every frame to a second decoder that
 *    renders to a surface and logs how long that one takes
 *  - timing split per frame: queueing the input, waiting for the output, mapping it
 *  - 0.31 "reader": the decoder renders into a CPU readable AImageReader instead of handing out
 *    ByteBuffers, and FreeRDP reads the planes of that image (TASARIM.md 6m)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <dlfcn.h>
#include <time.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>

#include <winpr/wlog.h>
#include <winpr/assert.h>
#include <winpr/library.h>

#include <freerdp/log.h>
#include <freerdp/codec/h264.h>

#include <android/hardware_buffer.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include "h264.h"
#include "h264_sps.h"

static const char* CODEC_NAME = "video/avc";

static const int COLOR_FormatYUV420Planar = 19;
static const int COLOR_FormatYUV420SemiPlanar = 21;

/* https://developer.android.com/reference/android/media/MediaCodec#qualityFloor */
static const int MEDIACODEC_MINIMUM_WIDTH = 320;
static const int MEDIACODEC_MINIMUM_HEIGHT = 240;

#define MC_INPUT_TIMEOUT_US 100000 /* per attempt */
#define MC_OUTPUT_TIMEOUT_US 10000 /* per attempt */
#define MC_MAX_WAIT_MS 1500        /* give up on a frame after this */
#define MC_STATS_EVERY 40          /* frames */

#define FIX_SIZE 1u
#define FIX_SPS 2u
#define FIX_AUD 4u
#define FIX_AMLL 8u
#define FIX_NV12 16u
#define FIX_SW 32u
#define FIX_PROBE 64u
#define FIX_READER 128u

#define READER_IMAGES 4

#define SHADOW_RING 16
#define SHADOW_WAIT_US 200000 /* the probe never holds a frame up longer than this */

typedef struct
{
	AMediaCodec* decoder;
	AMediaFormat* inputFormat;
	AMediaFormat* outputFormat;
	int32_t width;
	int32_t height;
	int32_t outputWidth;
	int32_t outputHeight;
	int32_t outputStride;
	int32_t outputSliceHeight;
	int32_t outputColorFormat;
	ssize_t currentOutputBufferIndex;

	/* scratch planes for de-interleaving NV12 */
	BYTE* uvScratch;
	size_t uvScratchSize;

	/* BOXTORDP_H264FIX */
	unsigned fixes;
	BOOL started;
	BYTE* fixBuffer;
	size_t fixBufferSize;

	/* "reader": output goes to this image reader; the image stays ours until the next frame */
	AImageReader* reader;
	AImage* currentImage;
	uint64_t statImageUs;

	/* "probe": the same frames through a second decoder that renders to a surface */
	AMediaCodec* shadow;
	AImageReader* shadowReader;
	BOOL shadowStarted;
	BOOL shadowBroken;
	uint64_t shadowPts[SHADOW_RING];
	uint64_t shadowQueuedAt[SHADOW_RING];
	unsigned shadowNext;

	/* statistics */
	uint64_t statFrames;
	uint64_t statTotalUs;
	uint64_t statMaxUs;
	uint64_t statRetries;
	uint64_t statInUs;
	uint64_t statOutUs;
	uint64_t statMapUs;
	uint64_t shadowFrames;
	uint64_t shadowTotalUs;
	uint64_t shadowMaxUs;
	uint64_t shadowLate;
} H264_CONTEXT_MEDIACODEC;

static uint64_t now_us(void)
{
	struct timespec ts = WINPR_C_ARRAY_INIT;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000ull + (uint64_t)ts.tv_nsec / 1000ull;
}

static unsigned read_fixes(void)
{
	const char* env = getenv("BOXTORDP_H264FIX");
	unsigned fixes = 0;
	if (!env)
		return 0;
	if (strstr(env, "all"))
		return FIX_SIZE | FIX_SPS | FIX_AUD;
	if (strstr(env, "size"))
		fixes |= FIX_SIZE;
	if (strstr(env, "sps"))
		fixes |= FIX_SPS;
	if (strstr(env, "aud"))
		fixes |= FIX_AUD;
	if (strstr(env, "amll"))
		fixes |= FIX_AMLL;
	if (strstr(env, "nv12"))
		fixes |= FIX_NV12;
	if (strstr(env, "sw"))
		fixes |= FIX_SW;
	if (strstr(env, "probe"))
		fixes |= FIX_PROBE;
	if (strstr(env, "reader"))
		fixes |= FIX_READER;
	return fixes;
}

/* FreeRDP makes a decoder per surface, several per session: say these things once. */
static void log_once(H264_CONTEXT* h264, AMediaCodec* decoder, unsigned fixes)
{
	static BOOL done = FALSE;
	if (done)
		return;
	done = TRUE;

	WLog_Print(h264->log, WLOG_INFO,
	           "RdpPerf h264 fixes: size=%d sps=%d aud=%d amll=%d nv12=%d sw=%d probe=%d reader=%d",
	           (fixes & FIX_SIZE) ? 1 : 0, (fixes & FIX_SPS) ? 1 : 0, (fixes & FIX_AUD) ? 1 : 0,
	           (fixes & FIX_AMLL) ? 1 : 0, (fixes & FIX_NV12) ? 1 : 0, (fixes & FIX_SW) ? 1 : 0,
	           (fixes & FIX_PROBE) ? 1 : 0, (fixes & FIX_READER) ? 1 : 0);

	/* AMediaCodec_getName is API 28; this library is built for 26, so look it up at run time */
	typedef media_status_t (*get_name_fn)(AMediaCodec*, char**);
	typedef void (*release_name_fn)(AMediaCodec*, char*);
	void* ndk = dlopen("libmediandk.so", RTLD_NOW);
	get_name_fn getName = ndk ? (get_name_fn)dlsym(ndk, "AMediaCodec_getName") : nullptr;
	release_name_fn releaseName =
	    ndk ? (release_name_fn)dlsym(ndk, "AMediaCodec_releaseName") : nullptr;
	char* name = nullptr;
	if (getName && releaseName && getName(decoder, &name) == AMEDIA_OK && name)
	{
		WLog_Print(h264->log, WLOG_INFO, "RdpPerf MediaCodec decoder [%s]", name);
		releaseName(decoder, name);
	}
	else
		WLog_Print(h264->log, WLOG_INFO, "RdpPerf MediaCodec decoder name unavailable");
	if (ndk)
		dlclose(ndk);
}

/* Logged whenever the server's SPS says something different from the last one logged. */
static void log_sps(H264_CONTEXT* h264, const sps_info* info)
{
	static char last[256];
	char text[256];
	sps_describe(info, text, sizeof(text));
	if (strcmp(text, last) == 0)
		return;
	strcpy(last, text);
	WLog_Print(h264->log, WLOG_INFO, "RdpPerf h264 server SPS: %s", text);
}

static int configure_and_start(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys);

/* colorFormat 0: the decoder renders to a surface and picks its own */
static AMediaFormat* mediacodec_format_new(wLog* log, int width, int height, int colorFormat,
                                           unsigned fixes)
{
	const char* media_format;
	AMediaFormat* format = AMediaFormat_new();
	if (format == nullptr)
	{
		WLog_Print(log, WLOG_ERROR, "AMediaFormat_new failed");
		return nullptr;
	}

	AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, CODEC_NAME);
	AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, width);
	AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, height);
	if (colorFormat)
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_COLOR_FORMAT, colorFormat);

	/* Interactive use: one frame in, one frame out, no reordering queue.
	 * "low-latency" is the framework key (API 30+), the others are vendor
	 * extensions that are silently ignored where unknown. */
	AMediaFormat_setInt32(format, "low-latency", 1);
	AMediaFormat_setInt32(format, "vendor.low-latency.enable", 1);                    /* Amlogic */
	AMediaFormat_setInt32(format, "vendor.qti-ext-dec-low-latency.enable", 1);        /* Qualcomm */
	AMediaFormat_setInt32(format, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1);
	AMediaFormat_setInt32(format, "vendor.rtc-ext-dec-low-latency.enable", 1);        /* Realtek */
	AMediaFormat_setInt32(format, "priority", 0);                                     /* realtime */
	/* the key this Amlogic decoder itself lists (0.29 probe); the one above is not among them */
	if (fixes & FIX_AMLL)
		AMediaFormat_setInt32(format, "vendor.START.low-latency.enable", 1);

	media_format = AMediaFormat_toString(format);
	if (media_format == nullptr)
	{
		WLog_Print(log, WLOG_ERROR, "AMediaFormat_toString failed");
		AMediaFormat_delete(format);
		return nullptr;
	}

	WLog_Print(log, WLOG_INFO, "RdpPerf MediaCodec configuring with format [%s]", media_format);

	return format;
}

static void set_mediacodec_format(H264_CONTEXT* h264, AMediaFormat** formatVariable,
                                  AMediaFormat* newFormat)
{
	media_status_t status = AMEDIA_OK;

	WINPR_ASSERT(h264);
	WINPR_ASSERT(formatVariable);

	if (*formatVariable == newFormat)
		return;

	if (*formatVariable != nullptr)
	{
		status = AMediaFormat_delete(*formatVariable);
		if (status != AMEDIA_OK)
		{
			WLog_Print(h264->log, WLOG_ERROR, "Error AMediaFormat_delete %d", status);
		}
	}

	*formatVariable = newFormat;
}

static int update_mediacodec_outputformat(H264_CONTEXT* h264)
{
	H264_CONTEXT_MEDIACODEC* sys;
	AMediaFormat* outputFormat;
	const char* mediaFormatName;
	int32_t outputWidth = 0;
	int32_t outputHeight = 0;
	int32_t stride = 0;
	int32_t sliceHeight = 0;
	int32_t colorFormat = 0;

	WINPR_ASSERT(h264);

	sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
	WINPR_ASSERT(sys);

	outputFormat = AMediaCodec_getOutputFormat(sys->decoder);
	if (outputFormat == nullptr)
	{
		WLog_Print(h264->log, WLOG_ERROR, "AMediaCodec_getOutputFormat failed");
		return -1;
	}
	set_mediacodec_format(h264, &sys->outputFormat, outputFormat);

	mediaFormatName = AMediaFormat_toString(sys->outputFormat);
	WLog_Print(h264->log, WLOG_INFO, "RdpPerf MediaCodec output format [%s]",
	           mediaFormatName ? mediaFormatName : "?");

	if (!AMediaFormat_getInt32(sys->outputFormat, AMEDIAFORMAT_KEY_WIDTH, &outputWidth))
	{
		WLog_Print(h264->log, WLOG_ERROR, "AMediaFormat_getInt32 failed getting width");
		return -1;
	}

	if (!AMediaFormat_getInt32(sys->outputFormat, AMEDIAFORMAT_KEY_HEIGHT, &outputHeight))
	{
		WLog_Print(h264->log, WLOG_ERROR, "AMediaFormat_getInt32 failed getting height");
		return -1;
	}

	if (!AMediaFormat_getInt32(sys->outputFormat, AMEDIAFORMAT_KEY_STRIDE, &stride) || (stride <= 0))
		stride = outputWidth;
	if (!AMediaFormat_getInt32(sys->outputFormat, "slice-height", &sliceHeight) ||
	    (sliceHeight <= 0))
		sliceHeight = outputHeight;
	if (!AMediaFormat_getInt32(sys->outputFormat, AMEDIAFORMAT_KEY_COLOR_FORMAT, &colorFormat))
		colorFormat = COLOR_FormatYUV420Planar;

	if (stride < outputWidth)
		stride = outputWidth;
	if (sliceHeight < outputHeight)
		sliceHeight = outputHeight;

	sys->outputWidth = outputWidth;
	sys->outputHeight = outputHeight;
	sys->outputStride = stride;
	sys->outputSliceHeight = sliceHeight;
	sys->outputColorFormat = colorFormat;

	return 1;
}

static void release_current_outputbuffer(H264_CONTEXT* h264)
{
	media_status_t status = AMEDIA_OK;
	H264_CONTEXT_MEDIACODEC* sys;

	WINPR_ASSERT(h264);
	sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
	WINPR_ASSERT(sys);

	if (sys->currentImage)
	{
		AImage_delete(sys->currentImage);
		sys->currentImage = nullptr;
	}

	if (sys->currentOutputBufferIndex < 0)
	{
		return;
	}

	status = AMediaCodec_releaseOutputBuffer(sys->decoder, sys->currentOutputBufferIndex, FALSE);
	if (status != AMEDIA_OK)
	{
		WLog_Print(h264->log, WLOG_ERROR, "Error AMediaCodec_releaseOutputBuffer %d", status);
	}

	sys->currentOutputBufferIndex = -1;
}

static int mediacodec_compress(H264_CONTEXT* h264, const BYTE** pSrcYuv, const UINT32* pStride,
                               BYTE** ppDstData, UINT32* pDstSize)
{
	WINPR_ASSERT(h264);
	WINPR_UNUSED(pSrcYuv);
	WINPR_UNUSED(pStride);
	WINPR_UNUSED(ppDstData);
	WINPR_UNUSED(pDstSize);

	WLog_Print(h264->log, WLOG_ERROR, "MediaCodec is not supported as an encoder");
	return -1;
}

/* Map the decoder output buffer to the three planes FreeRDP expects. */
static int mediacodec_map_output(H264_CONTEXT* h264, uint8_t* buffer, size_t size)
{
	H264_CONTEXT_MEDIACODEC* sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
	BYTE** pYUVData = h264->pYUVData;
	UINT32* iStride = h264->iStride;

	const size_t stride = (size_t)sys->outputStride;
	const size_t sliceHeight = (size_t)sys->outputSliceHeight;
	const size_t chromaW = ((size_t)sys->outputWidth + 1) / 2;
	const size_t chromaH = ((size_t)sys->outputHeight + 1) / 2;
	const size_t lumaSize = stride * sliceHeight;

	if (sys->outputColorFormat == COLOR_FormatYUV420Planar)
	{
		const size_t cStride = (stride + 1) / 2;
		const size_t cSlice = (sliceHeight + 1) / 2;
		if (size < lumaSize + cStride * cSlice + cStride * chromaH)
		{
			WLog_Print(h264->log, WLOG_ERROR,
			           "MediaCodec I420 buffer too small: %" PRIuz " (stride %" PRIuz
			           " slice %" PRIuz ")",
			           size, stride, sliceHeight);
			return -1;
		}
		iStride[0] = (UINT32)stride;
		iStride[1] = (UINT32)cStride;
		iStride[2] = (UINT32)cStride;
		pYUVData[0] = buffer;
		pYUVData[1] = buffer + lumaSize;
		pYUVData[2] = buffer + lumaSize + cStride * cSlice;
	}
	else
	{
		/* NV12 (semi planar) - also what "flexible" and most vendor formats are in practice */
		if (size < lumaSize + stride * (chromaH - 1) + chromaW * 2)
		{
			WLog_Print(h264->log, WLOG_ERROR,
			           "MediaCodec NV12 buffer too small: %" PRIuz " (stride %" PRIuz
			           " slice %" PRIuz " fmt 0x%x)",
			           size, stride, sliceHeight, (unsigned)sys->outputColorFormat);
			return -1;
		}

		const size_t need = chromaW * chromaH * 2;
		if (sys->uvScratchSize < need)
		{
			BYTE* tmp = realloc(sys->uvScratch, need);
			if (!tmp)
				return -1;
			sys->uvScratch = tmp;
			sys->uvScratchSize = need;
		}

		BYTE* dstU = sys->uvScratch;
		BYTE* dstV = sys->uvScratch + chromaW * chromaH;
		const uint8_t* src = buffer + lumaSize;
		for (size_t y = 0; y < chromaH; y++)
		{
			const uint8_t* line = src + y * stride;
			BYTE* u = dstU + y * chromaW;
			BYTE* v = dstV + y * chromaW;
			for (size_t x = 0; x < chromaW; x++)
			{
				u[x] = line[2 * x];
				v[x] = line[2 * x + 1];
			}
		}

		iStride[0] = (UINT32)stride;
		iStride[1] = (UINT32)chromaW;
		iStride[2] = (UINT32)chromaW;
		pYUVData[0] = buffer;
		pYUVData[1] = dstU;
		pYUVData[2] = dstV;
	}

	h264->YUVWidth = (UINT32)sys->outputWidth;
	h264->YUVHeight = (UINT32)sys->outputHeight;
	return 1;
}

/* Points FreeRDP at the planes of a YUV_420_888 image: planar (pixel stride 1) directly,
 * semi planar (pixel stride 2) through the same scratch planes as the NV12 ByteBuffer path. */
static int mediacodec_map_image(H264_CONTEXT* h264, AImage* image)
{
	H264_CONTEXT_MEDIACODEC* sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
	int32_t width = 0;
	int32_t height = 0;
	uint8_t* data[3] = { nullptr, nullptr, nullptr };
	int len[3] = { 0, 0, 0 };
	int32_t rowStride[3] = { 0, 0, 0 };
	int32_t pixelStride[3] = { 1, 1, 1 };

	if (AImage_getWidth(image, &width) != AMEDIA_OK || AImage_getHeight(image, &height) != AMEDIA_OK)
		return -1;
	for (int i = 0; i < 3; i++)
	{
		if (AImage_getPlaneData(image, i, &data[i], &len[i]) != AMEDIA_OK ||
		    AImage_getPlaneRowStride(image, i, &rowStride[i]) != AMEDIA_OK)
			return -1;
		if (i > 0 && AImage_getPlanePixelStride(image, i, &pixelStride[i]) != AMEDIA_OK)
			return -1;
	}

	/* the picture is the configured size; the image may be padded (1088 lines for 1080) */
	if (width > sys->width)
		width = sys->width;
	if (height > sys->height)
		height = sys->height;

	BYTE** pYUVData = h264->pYUVData;
	UINT32* iStride = h264->iStride;
	pYUVData[0] = data[0];
	iStride[0] = (UINT32)rowStride[0];

	if (pixelStride[1] == 1 && pixelStride[2] == 1)
	{
		pYUVData[1] = data[1];
		pYUVData[2] = data[2];
		iStride[1] = (UINT32)rowStride[1];
		iStride[2] = (UINT32)rowStride[2];
	}
	else
	{
		const size_t chromaW = ((size_t)width + 1) / 2;
		const size_t chromaH = ((size_t)height + 1) / 2;
		const size_t need = chromaW * chromaH * 2;
		if (sys->uvScratchSize < need)
		{
			BYTE* tmp = realloc(sys->uvScratch, need);
			if (!tmp)
				return -1;
			sys->uvScratch = tmp;
			sys->uvScratchSize = need;
		}
		BYTE* dstU = sys->uvScratch;
		BYTE* dstV = sys->uvScratch + chromaW * chromaH;
		for (size_t y = 0; y < chromaH; y++)
		{
			const uint8_t* u = data[1] + y * (size_t)rowStride[1];
			const uint8_t* v = data[2] + y * (size_t)rowStride[2];
			BYTE* du = dstU + y * chromaW;
			BYTE* dv = dstV + y * chromaW;
			for (size_t x = 0; x < chromaW; x++)
			{
				du[x] = u[x * (size_t)pixelStride[1]];
				dv[x] = v[x * (size_t)pixelStride[2]];
			}
		}
		pYUVData[1] = dstU;
		pYUVData[2] = dstV;
		iStride[1] = (UINT32)chromaW;
		iStride[2] = (UINT32)chromaW;
	}

	sys->outputWidth = width;
	sys->outputHeight = height;
	sys->outputStride = rowStride[0];
	sys->outputColorFormat = pixelStride[1] == 1 ? COLOR_FormatYUV420Planar : COLOR_FormatYUV420SemiPlanar;
	h264->YUVWidth = (UINT32)width;
	h264->YUVHeight = (UINT32)height;
	return 1;
}

/* Queues one access unit, split over input buffers if it does not fit in one. */
static int queue_access_unit(H264_CONTEXT* h264, AMediaCodec* codec, const BYTE* data,
                             UINT32 size, uint64_t pts, uint64_t deadline)
{
	UINT32 offset = 0;
	while (offset < size)
	{
		const ssize_t inputBufferId = AMediaCodec_dequeueInputBuffer(codec, MC_INPUT_TIMEOUT_US);
		if (inputBufferId < 0)
		{
			if (now_us() > deadline)
			{
				WLog_Print(h264->log, WLOG_ERROR, "RdpPerf MediaCodec input buffer timeout");
				return -1;
			}
			continue;
		}

		size_t inputBufferSize = 0;
		uint8_t* inputBuffer =
		    AMediaCodec_getInputBuffer(codec, (size_t)inputBufferId, &inputBufferSize);
		if (inputBuffer == nullptr)
		{
			WLog_Print(h264->log, WLOG_ERROR, "AMediaCodec_getInputBuffer failed");
			return -1;
		}

		size_t toCopy = size - offset;
		if (toCopy > inputBufferSize)
			toCopy = inputBufferSize;

		memcpy(inputBuffer, &data[offset], toCopy);
		offset += (UINT32)toCopy;

		const media_status_t status =
		    AMediaCodec_queueInputBuffer(codec, (size_t)inputBufferId, 0, toCopy, pts, 0);
		if (status != AMEDIA_OK)
		{
			WLog_Print(h264->log, WLOG_ERROR, "Error AMediaCodec_queueInputBuffer %d", status);
			return -1;
		}
	}
	return 1;
}

static void shadow_stop(H264_CONTEXT_MEDIACODEC* sys)
{
	if (sys->shadow)
	{
		if (sys->shadowStarted)
			AMediaCodec_stop(sys->shadow);
		AMediaCodec_delete(sys->shadow);
		sys->shadow = nullptr;
	}
	if (sys->shadowReader)
	{
		AImageReader_delete(sys->shadowReader);
		sys->shadowReader = nullptr;
	}
	sys->shadowStarted = FALSE;
}

/*
 * "probe": a second hardware decoder, configured exactly like the first but with a surface as
 * its output, which is what drawing straight from the decoder ("zero copy") would do. Nothing
 * of it reaches the screen; the surface belongs to an image reader that is emptied as it fills.
 * If this decoder hands frames back in a few milliseconds where the first takes ~47 ms, the time
 * goes into bringing the picture out to ordinary memory, not into decoding (TASARIM.md 6m).
 */
static void shadow_start(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys)
{
	shadow_stop(sys);
	if (sys->shadowBroken)
		return;

	ANativeWindow* window = nullptr;
	AMediaFormat* format = nullptr;
	const char* failed = nullptr;

	if (AImageReader_newWithUsage(sys->width, sys->height, AIMAGE_FORMAT_PRIVATE,
	                              AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 8,
	                              &sys->shadowReader) != AMEDIA_OK)
		failed = "AImageReader_newWithUsage";
	else if (AImageReader_getWindow(sys->shadowReader, &window) != AMEDIA_OK || !window)
		failed = "AImageReader_getWindow";
	else if (!(sys->shadow = AMediaCodec_createDecoderByType(CODEC_NAME)))
		failed = "AMediaCodec_createDecoderByType";
	else if (!(format = mediacodec_format_new(h264->log, sys->width, sys->height, 0,
	                                          sys->fixes & FIX_AMLL)))
		failed = "AMediaFormat_new";
	else if (AMediaCodec_configure(sys->shadow, format, window, nullptr, 0) != AMEDIA_OK)
		failed = "AMediaCodec_configure (surface)";
	else if (AMediaCodec_start(sys->shadow) != AMEDIA_OK)
		failed = "AMediaCodec_start";
	else
		sys->shadowStarted = TRUE;

	if (format)
		AMediaFormat_delete(format);

	if (failed)
	{
		/* one failure is enough to know; do not keep trying on every size change */
		WLog_Print(h264->log, WLOG_WARN, "RdpPerf probe: surface decoder unavailable (%s)",
		           failed);
		sys->shadowBroken = TRUE;
		shadow_stop(sys);
		return;
	}
	WLog_Print(h264->log, WLOG_INFO, "RdpPerf probe: surface decoder started at %dx%d",
	           sys->width, sys->height);
}

static void shadow_drain_images(H264_CONTEXT_MEDIACODEC* sys)
{
	AImage* image = nullptr;
	while (AImageReader_acquireNextImage(sys->shadowReader, &image) == AMEDIA_OK && image)
	{
		AImage_delete(image);
		image = nullptr;
	}
}

/* Collects what the surface decoder has finished; waitUs 0 only takes what is already there.
 * Returns TRUE once the frame with the given pts has come out. */
static BOOL shadow_collect(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys, uint64_t pts,
                           int64_t waitUs)
{
	const uint64_t until = now_us() + (uint64_t)(waitUs > 0 ? waitUs : 0);
	for (;;)
	{
		AMediaCodecBufferInfo info = WINPR_C_ARRAY_INIT;
		const ssize_t id =
		    AMediaCodec_dequeueOutputBuffer(sys->shadow, &info, waitUs > 0 ? MC_OUTPUT_TIMEOUT_US : 0);
		if (id >= 0)
		{
			const uint64_t now = now_us();
			for (unsigned i = 0; i < SHADOW_RING; i++)
			{
				if (sys->shadowQueuedAt[i] && sys->shadowPts[i] == (uint64_t)info.presentationTimeUs)
				{
					const uint64_t took = now - sys->shadowQueuedAt[i];
					sys->shadowQueuedAt[i] = 0;
					sys->shadowFrames++;
					sys->shadowTotalUs += took;
					if (took > sys->shadowMaxUs)
						sys->shadowMaxUs = took;
					break;
				}
			}
			AMediaCodec_releaseOutputBuffer(sys->shadow, (size_t)id, TRUE);
			shadow_drain_images(sys);
			if ((uint64_t)info.presentationTimeUs == pts)
				return TRUE;
			continue;
		}
		if (id != AMEDIACODEC_INFO_TRY_AGAIN_LATER && id != AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED &&
		    id != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED)
		{
			WLog_Print(h264->log, WLOG_WARN, "RdpPerf probe: surface decoder failed (%d)", (int)id);
			sys->shadowBroken = TRUE;
			shadow_stop(sys);
			return FALSE;
		}
		if (waitUs <= 0 || now_us() > until)
			return FALSE;
	}
}

static void shadow_decode(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys, const BYTE* data,
                          UINT32 size, uint64_t pts)
{
	if (!sys->shadowStarted)
		return;

	shadow_collect(h264, sys, 0, 0); /* frames that came out late */
	if (!sys->shadowStarted)
		return;

	const unsigned slot = sys->shadowNext++ % SHADOW_RING;
	sys->shadowPts[slot] = pts;
	sys->shadowQueuedAt[slot] = now_us();
	if (queue_access_unit(h264, sys->shadow, data, size, pts, now_us() + SHADOW_WAIT_US) < 0)
	{
		sys->shadowQueuedAt[slot] = 0;
		sys->shadowLate++;
		return;
	}
	if (!shadow_collect(h264, sys, pts, SHADOW_WAIT_US))
		sys->shadowLate++;
}

static int mediacodec_decompress(H264_CONTEXT* h264, const BYTE* pSrcData, UINT32 SrcSize)
{
	WINPR_ASSERT(h264);
	WINPR_ASSERT(pSrcData);

	H264_CONTEXT_MEDIACODEC* sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
	WINPR_ASSERT(sys);

	const uint64_t start = now_us();
	const uint64_t deadline = start + (uint64_t)MC_MAX_WAIT_MS * 1000ull;

	release_current_outputbuffer(h264);

	if (sys->width != (int32_t)h264->width || sys->height != (int32_t)h264->height)
	{
		sys->width = (int32_t)h264->width;
		sys->height = (int32_t)h264->height;

		if (sys->width < MEDIACODEC_MINIMUM_WIDTH || sys->height < MEDIACODEC_MINIMUM_HEIGHT)
		{
			WLog_Print(h264->log, WLOG_ERROR,
			           "MediaCodec got width or height smaller than minimum [%d,%d]", sys->width,
			           sys->height);
			return -1;
		}

		WLog_Print(h264->log, WLOG_INFO, "RdpPerf MediaCodec input size [%d,%d]", sys->width,
		           sys->height);

		if (sys->fixes & FIX_SIZE)
		{
			/* configured from scratch at the real size, low latency keys and all */
			if (configure_and_start(h264, sys) < 0)
				return -1;
		}
		else
		{
			AMediaFormat_setInt32(sys->inputFormat, AMEDIAFORMAT_KEY_WIDTH, sys->width);
			AMediaFormat_setInt32(sys->inputFormat, AMEDIAFORMAT_KEY_HEIGHT, sys->height);
			const media_status_t status = AMediaCodec_setParameters(sys->decoder, sys->inputFormat);
			if (status != AMEDIA_OK)
				WLog_Print(h264->log, WLOG_WARN, "AMediaCodec_setParameters failed: %d (ignored)",
				           status);

			if (update_mediacodec_outputformat(h264) < 0)
				return -1;
		}

		if (sys->fixes & FIX_PROBE)
			shadow_start(h264, sys);
	}

	/* Read the SPS until it has been seen, rewrite it (and add delimiters) when asked. */
	static BOOL spsSeenOnce = FALSE;
	if ((sys->fixes & (FIX_SPS | FIX_AUD)) || !spsSeenOnce)
	{
		const size_t need = (size_t)SrcSize + 64;
		if (sys->fixBufferSize < need)
		{
			BYTE* tmp = realloc(sys->fixBuffer, need);
			if (!tmp)
				return -1;
			sys->fixBuffer = tmp;
			sys->fixBufferSize = need;
		}
		sps_info info;
		int spsSeen = 0;
		const size_t fixed =
		    h264_fix_stream(pSrcData, SrcSize, sys->fixBuffer, sys->fixBufferSize,
		                    (sys->fixes & FIX_SPS) ? 1 : 0, (sys->fixes & FIX_AUD) ? 1 : 0, &info,
		                    &spsSeen);
		if (spsSeen)
		{
			spsSeenOnce = TRUE;
			log_sps(h264, &info);
		}
		if ((sys->fixes & (FIX_SPS | FIX_AUD)) && fixed > 0)
		{
			pSrcData = sys->fixBuffer;
			SrcSize = (UINT32)fixed;
		}
	}

	if (queue_access_unit(h264, sys->decoder, pSrcData, SrcSize, start, deadline) < 0)
		return -1;
	const uint64_t queued = now_us();
	uint64_t gotOutput = queued;
	uint64_t imageReady = 0;

	while (true)
	{
		AMediaCodecBufferInfo bufferInfo = WINPR_C_ARRAY_INIT;
		const ssize_t outputBufferId =
		    AMediaCodec_dequeueOutputBuffer(sys->decoder, &bufferInfo, MC_OUTPUT_TIMEOUT_US);
		if (outputBufferId >= 0)
		{
			gotOutput = now_us();
			if (sys->fixes & FIX_READER)
			{
				/* rendering hands the picture to the image reader; wait for it to arrive */
				AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, TRUE);
				AImage* image = nullptr;
				while (AImageReader_acquireNextImage(sys->reader, &image) != AMEDIA_OK || !image)
				{
					image = nullptr;
					if (now_us() > deadline)
					{
						WLog_Print(h264->log, WLOG_ERROR,
						           "RdpPerf reader: no image %d ms after rendering", MC_MAX_WAIT_MS);
						return -1;
					}
					usleep(500);
				}
				sys->currentImage = image;
				imageReady = now_us();
				if (mediacodec_map_image(h264, image) < 0)
				{
					WLog_Print(h264->log, WLOG_ERROR, "RdpPerf reader: could not map the image");
					return -1;
				}
				break;
			}

			size_t outputBufferSize = 0;
			uint8_t* outputBuffer =
			    AMediaCodec_getOutputBuffer(sys->decoder, (size_t)outputBufferId, &outputBufferSize);
			sys->currentOutputBufferIndex = outputBufferId;
			if (!outputBuffer)
			{
				WLog_Print(h264->log, WLOG_ERROR, "AMediaCodec_getOutputBuffer failed");
				return -1;
			}

			if (mediacodec_map_output(h264, outputBuffer + bufferInfo.offset,
			                          outputBufferSize - (size_t)bufferInfo.offset) < 0)
				return -1;
			break;
		}
		else if (outputBufferId == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED)
		{
			if (update_mediacodec_outputformat(h264) < 0)
				return -1;
		}
		else if (outputBufferId == AMEDIACODEC_INFO_TRY_AGAIN_LATER)
		{
			sys->statRetries++;
			if (now_us() > deadline)
			{
				WLog_Print(h264->log, WLOG_ERROR,
				           "RdpPerf MediaCodec produced no frame within %d ms (decoder is "
				           "buffering, low latency mode not honoured?)",
				           MC_MAX_WAIT_MS);
				return -1;
			}
		}
		else if (outputBufferId == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED)
		{
			/* deprecated, ignore */
		}
		else
		{
			WLog_Print(h264->log, WLOG_ERROR,
			           "AMediaCodec_dequeueOutputBuffer returned unknown value [%d]",
			           (int)outputBufferId);
			return -1;
		}
	}

	const uint64_t done = now_us();
	const uint64_t took = done - start;
	sys->statFrames++;
	sys->statTotalUs += took;
	sys->statInUs += queued - start;
	sys->statOutUs += gotOutput - queued;
	if (imageReady)
	{
		sys->statImageUs += imageReady - gotOutput;
		sys->statMapUs += done - imageReady;
	}
	else
		sys->statMapUs += done - gotOutput;
	if (took > sys->statMaxUs)
		sys->statMaxUs = took;

	/* after the real frame, so the probe never delays what is shown */
	if (sys->fixes & FIX_PROBE)
		shadow_decode(h264, sys, pSrcData, SrcSize, start);

	if (sys->statFrames >= MC_STATS_EVERY)
	{
		const double n = (double)sys->statFrames;
		char probe[128] = "";
		if (sys->fixes & FIX_PROBE)
			(void)snprintf(probe, sizeof(probe),
			               " | surface decoder: avg %.1f ms, max %.1f ms, %" PRIu64 " frames, %" PRIu64
			               " late%s",
			               sys->shadowFrames ? (double)sys->shadowTotalUs / (double)sys->shadowFrames / 1000.0 : 0.0,
			               (double)sys->shadowMaxUs / 1000.0, sys->shadowFrames, sys->shadowLate,
			               sys->shadowBroken ? " (broken)" : "");
		WLog_Print(h264->log, WLOG_INFO,
		           "RdpPerf h264 decode: avg %.1f ms (queue %.1f, wait for output %.1f, image %.1f, "
		           "map %.1f), max %.1f ms over %" PRIu64 " frames, %" PRIu64
		           " waits, out %dx%d stride %d fmt 0x%x%s",
		           (double)sys->statTotalUs / n / 1000.0, (double)sys->statInUs / n / 1000.0,
		           (double)sys->statOutUs / n / 1000.0, (double)sys->statImageUs / n / 1000.0,
		           (double)sys->statMapUs / n / 1000.0,
		           (double)sys->statMaxUs / 1000.0, sys->statFrames, sys->statRetries,
		           sys->outputWidth, sys->outputHeight, sys->outputStride,
		           (unsigned)sys->outputColorFormat, probe);
		sys->statFrames = 0;
		sys->statTotalUs = 0;
		sys->statMaxUs = 0;
		sys->statRetries = 0;
		sys->statInUs = 0;
		sys->statOutUs = 0;
		sys->statMapUs = 0;
		sys->statImageUs = 0;
		sys->shadowFrames = 0;
		sys->shadowTotalUs = 0;
		sys->shadowMaxUs = 0;
		sys->shadowLate = 0;
	}

	return 1;
}

static void mediacodec_uninit(H264_CONTEXT* h264)
{
	media_status_t status = AMEDIA_OK;
	H264_CONTEXT_MEDIACODEC* sys;

	WINPR_ASSERT(h264);

	sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;

	if (!sys)
		return;

	if (sys->decoder != nullptr)
	{
		release_current_outputbuffer(h264);
		if (sys->started)
		{
			status = AMediaCodec_stop(sys->decoder);
			if (status != AMEDIA_OK)
			{
				WLog_Print(h264->log, WLOG_ERROR, "Error AMediaCodec_stop %d", status);
			}
		}

		status = AMediaCodec_delete(sys->decoder);
		if (status != AMEDIA_OK)
		{
			WLog_Print(h264->log, WLOG_ERROR, "Error AMediaCodec_delete %d", status);
		}

		sys->decoder = nullptr;
	}

	shadow_stop(sys);
	if (sys->reader)
	{
		AImageReader_delete(sys->reader);
		sys->reader = nullptr;
	}
	set_mediacodec_format(h264, &sys->inputFormat, nullptr);
	set_mediacodec_format(h264, &sys->outputFormat, nullptr);

	free(sys->uvScratch);
	free(sys->fixBuffer);
	free(sys);
	h264->pSystemData = nullptr;
}

/* (Re)configures the decoder for sys->width x sys->height and starts it. */
static int configure_and_start(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys)
{
	media_status_t status;

	if (sys->started)
	{
		release_current_outputbuffer(h264);
		status = AMediaCodec_stop(sys->decoder);
		if (status != AMEDIA_OK)
			WLog_Print(h264->log, WLOG_ERROR, "Error AMediaCodec_stop %d", status);
		sys->started = FALSE;
	}

	ANativeWindow* window = nullptr;
	if (sys->fixes & FIX_READER)
	{
		if (sys->reader)
		{
			AImageReader_delete(sys->reader);
			sys->reader = nullptr;
		}
		if (AImageReader_newWithUsage(sys->width, sys->height, AIMAGE_FORMAT_YUV_420_888,
		                              AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, READER_IMAGES,
		                              &sys->reader) != AMEDIA_OK ||
		    AImageReader_getWindow(sys->reader, &window) != AMEDIA_OK || !window)
		{
			WLog_Print(h264->log, WLOG_ERROR, "RdpPerf reader: could not create the image reader");
			return -1;
		}
	}

	set_mediacodec_format(
	    h264, &sys->inputFormat,
	    mediacodec_format_new(h264->log, sys->width, sys->height,
	                          (sys->fixes & FIX_READER) ? 0
	                          : (sys->fixes & FIX_NV12) ? COLOR_FormatYUV420SemiPlanar
	                                                    : COLOR_FormatYUV420Planar,
	                          sys->fixes));
	if (!sys->inputFormat)
		return -1;

	status = AMediaCodec_configure(sys->decoder, sys->inputFormat, window, nullptr, 0);
	if (status != AMEDIA_OK)
	{
		WLog_Print(h264->log, WLOG_ERROR, "AMediaCodec_configure failed: %d", status);
		return -1;
	}

	if (update_mediacodec_outputformat(h264) < 0)
	{
		WLog_Print(h264->log, WLOG_ERROR, "MediaCodec failed updating output format");
		return -1;
	}

	status = AMediaCodec_start(sys->decoder);
	if (status != AMEDIA_OK)
	{
		WLog_Print(h264->log, WLOG_ERROR, "AMediaCodec_start failed %d", status);
		return -1;
	}
	sys->started = TRUE;
	return 1;
}

static BOOL mediacodec_init(H264_CONTEXT* h264)
{
	H264_CONTEXT_MEDIACODEC* sys = nullptr;

	WINPR_ASSERT(h264);

	if (h264->Compressor)
	{
		WLog_Print(h264->log, WLOG_ERROR, "MediaCodec is not supported as an encoder");
		goto EXCEPTION;
	}

	sys = (H264_CONTEXT_MEDIACODEC*)calloc(1, sizeof(H264_CONTEXT_MEDIACODEC));

	if (!sys)
	{
		goto EXCEPTION;
	}

	h264->pSystemData = (void*)sys;

	sys->currentOutputBufferIndex = -1;

	// updated when we're given the height and width for the first time
	sys->width = sys->outputWidth = sys->outputStride = MEDIACODEC_MINIMUM_WIDTH;
	sys->height = sys->outputHeight = sys->outputSliceHeight = MEDIACODEC_MINIMUM_HEIGHT;
	sys->outputColorFormat = COLOR_FormatYUV420Planar;
	sys->fixes = read_fixes();
	if (sys->fixes & FIX_SW)
	{
		/* the comparison: a decoder that works in ordinary memory from the start */
		sys->decoder = AMediaCodec_createCodecByName("c2.android.avc.decoder");
		if (sys->decoder == nullptr)
			sys->decoder = AMediaCodec_createCodecByName("OMX.google.h264.decoder");
	}
	else
		sys->decoder = AMediaCodec_createDecoderByType(CODEC_NAME);
	if (sys->decoder == nullptr)
	{
		WLog_Print(h264->log, WLOG_ERROR, "MediaCodec: could not create a decoder");
		goto EXCEPTION;
	}

	log_once(h264, sys->decoder, sys->fixes);

	/* "reader" needs the real size for its images, so it implies "size" */
	if (sys->fixes & FIX_READER)
		sys->fixes |= FIX_SIZE;

	/* with "size" the first frame configures it, once the real size is known */
	if (!(sys->fixes & FIX_SIZE))
	{
		if (configure_and_start(h264, sys) < 0)
			goto EXCEPTION;
	}

	return TRUE;
EXCEPTION:
	mediacodec_uninit(h264);
	return FALSE;
}

const H264_CONTEXT_SUBSYSTEM g_Subsystem_mediacodec = { "MediaCodec", mediacodec_init,
	                                                    mediacodec_uninit, mediacodec_decompress,
	                                                    mediacodec_compress };
