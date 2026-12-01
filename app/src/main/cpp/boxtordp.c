// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

/*
 * Rdp-Client performance spike: a UI-less FreeRDP client for Android.
 *
 * - renders the GDI framebuffer straight into an ANativeWindow (no Java Bitmap/Canvas)
 * - forwards raw mouse and scancode keyboard input
 * - prints one "RdpPerf" line per second to logcat (fps, codecs in use, decode and blit times)
 *
 * Licensed under the Apache License, Version 2.0
 */

#include <jni.h>
#include <errno.h>
#include <limits.h>
#include <stdarg.h>
#include <stdio.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/stat.h>

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <winpr/crt.h>
#include <winpr/input.h>
#include <winpr/synch.h>
#include <winpr/thread.h>
#include <winpr/wlog.h>

#include <freerdp/freerdp.h>
#include <freerdp/client.h>
#include <freerdp/client/channels.h>
#include <freerdp/client/cmdline.h>
#include <freerdp/client/rdpdr.h>
#include <freerdp/client/rdpgfx.h>
#include <freerdp/channels/channels.h>
#include <freerdp/channels/rdpdr.h>
#include <freerdp/channels/rdpgfx.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/gdi/gfx.h>
#include <freerdp/graphics.h>
#include <freerdp/input.h>

#define LOG_TAG "BoxToRDP"
#define PERF_TAG "RdpPerf"

/* Roughly a long day of reconnect attempts; past this the log starts over. */
#define LOG_MAX_BYTES (2 * 1024 * 1024)
#define LOGI(...) spike_log(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) spike_log(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define PERF(...) spike_log(ANDROID_LOG_INFO, PERF_TAG, __VA_ARGS__)

/* Everything goes to logcat and to <files>/rdpperf.log: some production firmwares filter
 * logcat, the file can always be read with "adb shell run-as <package> cat files/rdpperf.log". */
static void spike_log(int prio, const char* tag, const char* fmt, ...)
    __attribute__((format(printf, 3, 4)));

#define JAVA_CLASS "tr/inversa/boxtordp/Native"

/* A redirected folder (a mounted USB stick, in practice). Java finds the path and hands it over;
 * FreeRDP's own hotplug watcher is useless on Android because it scans /proc/mounts and would find
 * /mnt/media_rw/<uuid>, which no app is allowed to read - the readable view is /storage/<uuid>. */
#define MAX_DRIVES 4

typedef struct
{
	BOOL used;
	BOOL announced; /* registered with the rdpdr channel, id is valid */
	unsigned failures; /* only the first rejection is logged, retries stay quiet */
	uint32_t id;
	char name[32];
	char path[512];
} spikeDrive;

typedef struct
{
	rdpClientContext common;

	HANDLE thread;

	/* windowLock: window, connected, framebuffer lifetime, cursor shape. Held while rendering.
	 * stateLock:  pending dirty rect, cursor position/visibility. Only ever held briefly, so the
	 *             FreeRDP thread and the UI thread never wait for the display. */
	pthread_mutex_t windowLock;
	pthread_mutex_t stateLock;
	pthread_cond_t renderCond;
	pthread_t renderThread;
	BOOL renderStarted;
	BOOL renderRun;
	BOOL pendingValid;
	int pendingX1;
	int pendingY1;
	int pendingX2;
	int pendingY2;

	ANativeWindow* window;
	BOOL connected;

	/* software cursor, composited into the window by the render thread */
	BOOL cursorNative;
	BOOL cursorVisible;
	BOOL cursorAnnounced;
	uint8_t* cursorPixels; /* BGRA, straight alpha */
	size_t cursorCapacity;
	int cursorW;
	int cursorH;
	int cursorHotX;
	int cursorHotY;
	int cursorX;
	int cursorY;

	RdpgfxClientContext* gfx;
	pcRdpgfxSurfaceCommand origSurfaceCommand;
	pcRdpgfxEndFrame origEndFrame;

	/* driveLock: rdpdr + drives. Drives may be handed over before the channel is up, they are
	 * queued and announced once it connects. */
	pthread_mutex_t driveLock;
	RdpdrClientContext* rdpdr;
	spikeDrive drives[MAX_DRIVES];

	/* statistics, reset once per second */
	uint64_t statStartUs;
	uint32_t statFrames;
	uint32_t statPaints;
	uint32_t statCodec[RDPGFX_CODECID_MAX + 1];
	uint64_t statDecodeUs;
	uint64_t statDecodeMaxUs;
	uint32_t statDecodes;
	uint32_t statBlits;
	uint64_t statBlitUs;
	uint64_t statBlitMaxUs;
	uint64_t statBlitPixels;
} spikeContext;

typedef struct
{
	rdpPointer pointer;
	size_t size;
	void* data;
	BOOL sent; /* pixels already handed to Java, which caches the icon by pointer address */
} spikePointer;

static JavaVM* gVm = NULL;
static jclass gNativeClass = NULL;
static jmethodID gOnConnected = NULL;
static jmethodID gOnDisconnected = NULL;
static jmethodID gOnPointerSet = NULL;
static jmethodID gOnPointerSelect = NULL;
static jmethodID gOnPointerFree = NULL;
static jmethodID gOnPointerHidden = NULL;
static jmethodID gOnPointerDefault = NULL;
static jmethodID gOnVerifyCertificate = NULL;

static FILE* gLogFile = NULL;
static pthread_mutex_t gLogLock = PTHREAD_MUTEX_INITIALIZER;

static void spike_log(int prio, const char* tag, const char* fmt, ...)
{
	char text[1024] = { 0 };
	va_list ap;
	va_start(ap, fmt);
	(void)vsnprintf(text, sizeof(text), fmt, ap);
	va_end(ap);

	__android_log_write(prio, tag, text);

	pthread_mutex_lock(&gLogLock);
	if (gLogFile)
	{
		struct timespec ts = { 0 };
		struct tm tm = { 0 };
		clock_gettime(CLOCK_REALTIME, &ts);
		localtime_r(&ts.tv_sec, &tm);
		fprintf(gLogFile, "%02d:%02d:%02d.%03ld %s: %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec,
		        ts.tv_nsec / 1000000L, tag, text);
		fflush(gLogFile);
	}
	pthread_mutex_unlock(&gLogLock);
}

static BOOL spike_wlog_message(const wLogMessage* msg)
{
	if (msg->TextString && (strstr(msg->TextString, "attaching current thread") ||
	                        strstr(msg->TextString, "check not implemented")))
		return TRUE;

	int prio = ANDROID_LOG_INFO;
	switch (msg->Level)
	{
		case WLOG_TRACE:
		case WLOG_DEBUG:
			prio = ANDROID_LOG_DEBUG;
			break;
		case WLOG_WARN:
			prio = ANDROID_LOG_WARN;
			break;
		case WLOG_ERROR:
		case WLOG_FATAL:
			prio = ANDROID_LOG_ERROR;
			break;
		default:
			break;
	}
	spike_log(prio, "FreeRDP", "%s%s", msg->PrefixString ? msg->PrefixString : "",
	          msg->TextString ? msg->TextString : "");
	return TRUE;
}

static void spike_log_open(const char* dir)
{
	char path[PATH_MAX] = { 0 };
	(void)snprintf(path, sizeof(path), "%s/rdpperf.log", dir);

	/* Appended, not truncated. This runs on every connect, and a reconnect is a connect: truncating
	   threw away the "session finished: 0x… (error info 0x…)" line that said why the session had
	   dropped in the first place - exactly the line the test loop needs. Capped so that a box
	   reconnecting all night cannot fill its own storage; over the cap it starts fresh. */
	struct stat st;
	const BOOL keep = (stat(path, &st) == 0) && (st.st_size < LOG_MAX_BYTES);

	pthread_mutex_lock(&gLogLock);
	if (gLogFile)
		fclose(gLogFile);
	gLogFile = fopen(path, keep ? "a" : "w");
	pthread_mutex_unlock(&gLogLock);

	LOGI("---- session log opened (%s) ----", keep ? "continued" : "started fresh");

	wLog* root = WLog_GetRoot();
	if (WLog_SetLogAppenderType(root, WLOG_APPENDER_CALLBACK))
	{
		wLogCallbacks callbacks = { 0 };
		callbacks.message = spike_wlog_message;
		(void)WLog_ConfigureAppender(WLog_GetLogAppender(root), "callbacks", &callbacks);
	}
}

static uint64_t now_us(void)
{
	struct timespec ts = { 0 };
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000ull + (uint64_t)ts.tv_nsec / 1000ull;
}

static JNIEnv* attach(BOOL* attached)
{
	JNIEnv* env = NULL;
	*attached = FALSE;
	if ((*gVm)->GetEnv(gVm, (void**)&env, JNI_VERSION_1_6) == JNI_OK)
		return env;
	if ((*gVm)->AttachCurrentThread(gVm, &env, NULL) != JNI_OK)
		return NULL;
	*attached = TRUE;
	return env;
}

static void detach(BOOL attached)
{
	if (attached)
		(*gVm)->DetachCurrentThread(gVm);
}

/* ------------------------------------------------------------------ statistics */

static const char* codec_name(UINT32 id)
{
	switch (id)
	{
		case RDPGFX_CODECID_UNCOMPRESSED:
			return "raw";
		case RDPGFX_CODECID_CAVIDEO:
			return "rfx";
		case RDPGFX_CODECID_CLEARCODEC:
			return "clear";
		case RDPGFX_CODECID_CAPROGRESSIVE:
		case RDPGFX_CODECID_CAPROGRESSIVE_V2:
			return "progressive";
		case RDPGFX_CODECID_PLANAR:
			return "planar";
		case RDPGFX_CODECID_AVC420:
			return "avc420";
		case RDPGFX_CODECID_ALPHA:
			return "alpha";
		case RDPGFX_CODECID_AVC444:
			return "avc444";
		case RDPGFX_CODECID_AVC444v2:
			return "avc444v2";
		default:
			return "other";
	}
}

static void stats_report(spikeContext* ctx)
{
	const uint64_t now = now_us();
	if (ctx->statStartUs == 0)
		ctx->statStartUs = now;

	const uint64_t elapsed = now - ctx->statStartUs;
	if (elapsed < 1000000ull)
		return;

	if (ctx->statPaints > 0)
	{
		char codecs[256] = { 0 };
		size_t off = 0;
		for (UINT32 i = 0; i <= RDPGFX_CODECID_MAX; i++)
		{
			if (ctx->statCodec[i] == 0)
				continue;
			const int n = snprintf(&codecs[off], sizeof(codecs) - off, "%s%s=%u", off ? " " : "",
			                       codec_name(i), ctx->statCodec[i]);
			if ((n < 0) || ((size_t)n >= sizeof(codecs) - off))
				break;
			off += (size_t)n;
		}

		const double secs = (double)elapsed / 1000000.0;
		PERF("fps=%.1f paints=%.1f/s gfx[%s] decode avg=%.1fms max=%.1fms (%u) present avg=%.1fms "
		     "max=%.1fms (%u) %.1fMpx/s",
		     (double)ctx->statFrames / secs, (double)ctx->statPaints / secs,
		     off ? codecs : "none",
		     ctx->statDecodes ? (double)ctx->statDecodeUs / ctx->statDecodes / 1000.0 : 0.0,
		     (double)ctx->statDecodeMaxUs / 1000.0, ctx->statDecodes,
		     ctx->statBlits ? (double)ctx->statBlitUs / ctx->statBlits / 1000.0 : 0.0,
		     (double)ctx->statBlitMaxUs / 1000.0, ctx->statBlits,
		     (double)ctx->statBlitPixels / 1000000.0 / secs);
	}

	ctx->statStartUs = now;
	ctx->statFrames = 0;
	ctx->statPaints = 0;
	memset(ctx->statCodec, 0, sizeof(ctx->statCodec));
	ctx->statDecodeUs = 0;
	ctx->statDecodeMaxUs = 0;
	ctx->statDecodes = 0;
	ctx->statBlits = 0;
	ctx->statBlitUs = 0;
	ctx->statBlitMaxUs = 0;
	ctx->statBlitPixels = 0;
}

/* ------------------------------------------------------------------ rendering */

/* Blends the part of the software cursor that falls into [l,t)-(r,b) onto the locked buffer.
 * windowLock held; position/visibility are a snapshot taken under stateLock. */
static void draw_cursor_locked(spikeContext* ctx, ANativeWindow_Buffer* buf, int l, int t, int r,
                               int b, int posX, int posY, BOOL visible)
{
	if (!ctx->cursorNative || !visible || !ctx->cursorPixels)
		return;

	const int cx = posX - ctx->cursorHotX;
	const int cy = posY - ctx->cursorHotY;
	const int x0 = cx > l ? cx : l;
	const int y0 = cy > t ? cy : t;
	const int x1 = (cx + ctx->cursorW) < r ? (cx + ctx->cursorW) : r;
	const int y1 = (cy + ctx->cursorH) < b ? (cy + ctx->cursorH) : b;

	for (int y = y0; y < y1; y++)
	{
		const uint8_t* src = ctx->cursorPixels + ((size_t)(y - cy) * (size_t)ctx->cursorW +
		                                          (size_t)(x0 - cx)) * 4u;
		uint8_t* dst = (uint8_t*)buf->bits + ((size_t)y * (size_t)buf->stride + (size_t)x0) * 4u;
		for (int x = x0; x < x1; x++, src += 4, dst += 4)
		{
			const unsigned a = src[3];
			if (a == 0)
				continue;
			if (a == 255)
			{
				dst[0] = src[2];
				dst[1] = src[1];
				dst[2] = src[0];
				continue;
			}
			const unsigned ia = 255u - a;
			dst[0] = (uint8_t)((src[2] * a + dst[0] * ia + 127u) / 255u);
			dst[1] = (uint8_t)((src[1] * a + dst[1] * ia + 127u) / 255u);
			dst[2] = (uint8_t)((src[0] * a + dst[2] * ia + 127u) / 255u);
		}
	}
}

/* Copies [x1,y1)-(x2,y2) of the GDI framebuffer (plus the cursor) to the window.
 * windowLock must be held. */
static void blit_locked(spikeContext* ctx, int x1, int y1, int x2, int y2)
{
	rdpGdi* gdi = ctx->common.context.gdi;
	if (!ctx->connected || !ctx->window || !gdi || !gdi->primary_buffer)
		return;

	if (x1 < 0)
		x1 = 0;
	if (y1 < 0)
		y1 = 0;
	if (x2 > gdi->width)
		x2 = gdi->width;
	if (y2 > gdi->height)
		y2 = gdi->height;
	if ((x2 <= x1) || (y2 <= y1))
		return;

	ANativeWindow_Buffer buf = { 0 };
	ARect dirty = { x1, y1, x2, y2 };

	if (ANativeWindow_lock(ctx->window, &buf, &dirty) != 0)
		return;

	/* as late as possible, so the cursor is where the mouse is right now */
	pthread_mutex_lock(&ctx->stateLock);
	const int posX = ctx->cursorX;
	const int posY = ctx->cursorY;
	const BOOL visible = ctx->cursorVisible;
	pthread_mutex_unlock(&ctx->stateLock);

	/* the system may have grown the dirty rect (buffer age), honour it */
	int l = dirty.left < 0 ? 0 : dirty.left;
	int t = dirty.top < 0 ? 0 : dirty.top;
	int r = dirty.right;
	int b = dirty.bottom;
	if (r > buf.width)
		r = buf.width;
	if (r > gdi->width)
		r = gdi->width;
	if (b > buf.height)
		b = buf.height;
	if (b > gdi->height)
		b = gdi->height;

	if ((r > l) && (b > t))
	{
		const size_t bytes = (size_t)(r - l) * 4u;
		const uint8_t* src = gdi->primary_buffer + (size_t)t * gdi->stride + (size_t)l * 4u;
		uint8_t* dst = (uint8_t*)buf.bits + ((size_t)t * (size_t)buf.stride + (size_t)l) * 4u;
		for (int y = t; y < b; y++)
		{
			memcpy(dst, src, bytes);
			src += gdi->stride;
			dst += (size_t)buf.stride * 4u;
		}
		draw_cursor_locked(ctx, &buf, l, t, r, b, posX, posY, visible);
		ctx->statBlitPixels += (uint64_t)(r - l) * (uint64_t)(b - t);
	}
	ANativeWindow_unlockAndPost(ctx->window);
}

/* stateLock must be held */
static void add_dirty_locked(spikeContext* ctx, int x1, int y1, int x2, int y2)
{
	if ((x2 <= x1) || (y2 <= y1))
		return;

	if (!ctx->pendingValid)
	{
		ctx->pendingX1 = x1;
		ctx->pendingY1 = y1;
		ctx->pendingX2 = x2;
		ctx->pendingY2 = y2;
		ctx->pendingValid = TRUE;
	}
	else
	{
		if (x1 < ctx->pendingX1)
			ctx->pendingX1 = x1;
		if (y1 < ctx->pendingY1)
			ctx->pendingY1 = y1;
		if (x2 > ctx->pendingX2)
			ctx->pendingX2 = x2;
		if (y2 > ctx->pendingY2)
			ctx->pendingY2 = y2;
	}
	pthread_cond_signal(&ctx->renderCond);
}

static void add_dirty(spikeContext* ctx, int x1, int y1, int x2, int y2)
{
	pthread_mutex_lock(&ctx->stateLock);
	add_dirty_locked(ctx, x1, y1, x2, y2);
	pthread_mutex_unlock(&ctx->stateLock);
}

/* Presents whatever became dirty since the last frame. unlockAndPost paces this loop to the
 * display, so bursts of paints and mouse moves collapse into one buffer per vsync. */
static void* render_thread(void* arg)
{
	spikeContext* ctx = (spikeContext*)arg;

	for (;;)
	{
		pthread_mutex_lock(&ctx->stateLock);
		while (ctx->renderRun && !ctx->pendingValid)
			pthread_cond_wait(&ctx->renderCond, &ctx->stateLock);
		if (!ctx->renderRun)
		{
			pthread_mutex_unlock(&ctx->stateLock);
			break;
		}
		const int x1 = ctx->pendingX1;
		const int y1 = ctx->pendingY1;
		const int x2 = ctx->pendingX2;
		const int y2 = ctx->pendingY2;
		ctx->pendingValid = FALSE;
		pthread_mutex_unlock(&ctx->stateLock);

		const uint64_t start = now_us();
		pthread_mutex_lock(&ctx->windowLock);
		blit_locked(ctx, x1, y1, x2, y2);
		pthread_mutex_unlock(&ctx->windowLock);
		const uint64_t took = now_us() - start;

		ctx->statBlits++;
		ctx->statBlitUs += took;
		if (took > ctx->statBlitMaxUs)
			ctx->statBlitMaxUs = took;
	}
	return NULL;
}

typedef struct
{
	BOOL setPosition;
	int x;
	int y;
	BOOL setVisible;
	BOOL visible;
	const rdpPointer* shape;
	const uint8_t* pixels;
} cursorChange;

/* Changes cursor position/shape/visibility and schedules a repaint of the old and new area. */
static void cursor_update(spikeContext* ctx, const cursorChange* change)
{
	if (change->shape && change->pixels)
	{
		/* shape changes are rare; the render thread reads the pixels under windowLock */
		pthread_mutex_lock(&ctx->windowLock);
		pthread_mutex_lock(&ctx->stateLock);
		add_dirty_locked(ctx, ctx->cursorX - ctx->cursorHotX, ctx->cursorY - ctx->cursorHotY,
		                 ctx->cursorX - ctx->cursorHotX + ctx->cursorW,
		                 ctx->cursorY - ctx->cursorHotY + ctx->cursorH);
		pthread_mutex_unlock(&ctx->stateLock);

		const size_t need = 4u * change->shape->width * change->shape->height;
		if (need > ctx->cursorCapacity)
		{
			uint8_t* tmp = realloc(ctx->cursorPixels, need);
			if (tmp)
			{
				ctx->cursorPixels = tmp;
				ctx->cursorCapacity = need;
			}
		}
		if (need <= ctx->cursorCapacity)
		{
			memcpy(ctx->cursorPixels, change->pixels, need);
			ctx->cursorW = (int)change->shape->width;
			ctx->cursorH = (int)change->shape->height;
			ctx->cursorHotX = (int)change->shape->xPos;
			ctx->cursorHotY = (int)change->shape->yPos;
		}
		pthread_mutex_unlock(&ctx->windowLock);
	}

	pthread_mutex_lock(&ctx->stateLock);
	/* old position */
	add_dirty_locked(ctx, ctx->cursorX - ctx->cursorHotX, ctx->cursorY - ctx->cursorHotY,
	                 ctx->cursorX - ctx->cursorHotX + ctx->cursorW,
	                 ctx->cursorY - ctx->cursorHotY + ctx->cursorH);
	if (change->setPosition)
	{
		ctx->cursorX = change->x;
		ctx->cursorY = change->y;
	}
	if (change->setVisible)
		ctx->cursorVisible = change->visible;
	/* new position */
	add_dirty_locked(ctx, ctx->cursorX - ctx->cursorHotX, ctx->cursorY - ctx->cursorHotY,
	                 ctx->cursorX - ctx->cursorHotX + ctx->cursorW,
	                 ctx->cursorY - ctx->cursorHotY + ctx->cursorH);
	pthread_mutex_unlock(&ctx->stateLock);
}

static BOOL spike_begin_paint(rdpContext* context)
{
	WINPR_UNUSED(context);
	return TRUE;
}

static BOOL spike_end_paint(rdpContext* context)
{
	spikeContext* ctx = (spikeContext*)context;
	rdpGdi* gdi = context->gdi;

	if (!gdi || !gdi->primary || !gdi->primary->hdc || !gdi->primary->hdc->hwnd)
		return FALSE;

	HGDI_WND hwnd = gdi->primary->hdc->hwnd;
	const int ninvalid = hwnd->ninvalid;
	if (ninvalid < 1)
		return TRUE;

	const GDI_RGN* cinvalid = hwnd->cinvalid;
	if (!cinvalid)
		return FALSE;

	int x1 = cinvalid[0].x;
	int y1 = cinvalid[0].y;
	int x2 = cinvalid[0].x + cinvalid[0].w;
	int y2 = cinvalid[0].y + cinvalid[0].h;
	for (int i = 1; i < ninvalid; i++)
	{
		if (cinvalid[i].x < x1)
			x1 = cinvalid[i].x;
		if (cinvalid[i].y < y1)
			y1 = cinvalid[i].y;
		if (cinvalid[i].x + cinvalid[i].w > x2)
			x2 = cinvalid[i].x + cinvalid[i].w;
		if (cinvalid[i].y + cinvalid[i].h > y2)
			y2 = cinvalid[i].y + cinvalid[i].h;
	}

	add_dirty(ctx, x1, y1, x2, y2);

	ctx->statPaints++;
	if (!ctx->gfx)
		ctx->statFrames++; /* without the graphics pipeline every paint is a frame */

	hwnd->invalid->null = TRUE;
	hwnd->ninvalid = 0;

	stats_report(ctx);
	return TRUE;
}

static void apply_window_geometry(spikeContext* ctx)
{
	rdpGdi* gdi = ctx->common.context.gdi;
	if (ctx->window && gdi && (gdi->width > 0) && (gdi->height > 0))
		ANativeWindow_setBuffersGeometry(ctx->window, gdi->width, gdi->height,
		                                 WINDOW_FORMAT_RGBX_8888);
}

static BOOL spike_desktop_resize(rdpContext* context)
{
	spikeContext* ctx = (spikeContext*)context;
	rdpSettings* settings = context->settings;

	/* the UI thread repaints the cursor from the same framebuffer */
	pthread_mutex_lock(&ctx->windowLock);
	const BOOL ok =
	    gdi_resize(context->gdi, freerdp_settings_get_uint32(settings, FreeRDP_DesktopWidth),
	               freerdp_settings_get_uint32(settings, FreeRDP_DesktopHeight));
	if (ok)
		apply_window_geometry(ctx);
	pthread_mutex_unlock(&ctx->windowLock);
	return ok;
}

/* ------------------------------------------------------------------ graphics pipeline hooks */

static UINT spike_gfx_surface_command(RdpgfxClientContext* gfx, const RDPGFX_SURFACE_COMMAND* cmd)
{
	rdpGdi* gdi = (rdpGdi*)gfx->custom;
	spikeContext* ctx = (spikeContext*)gdi->context;

	const uint64_t start = now_us();
	const UINT rc = ctx->origSurfaceCommand(gfx, cmd);
	const uint64_t took = now_us() - start;

	const UINT32 id = (cmd->codecId <= RDPGFX_CODECID_MAX) ? cmd->codecId : RDPGFX_CODECID_MAX;
	ctx->statCodec[id]++;
	ctx->statDecodes++;
	ctx->statDecodeUs += took;
	if (took > ctx->statDecodeMaxUs)
		ctx->statDecodeMaxUs = took;
	return rc;
}

static UINT spike_gfx_end_frame(RdpgfxClientContext* gfx, const RDPGFX_END_FRAME_PDU* endFrame)
{
	rdpGdi* gdi = (rdpGdi*)gfx->custom;
	spikeContext* ctx = (spikeContext*)gdi->context;
	ctx->statFrames++;
	return ctx->origEndFrame(gfx, endFrame);
}

/* ------------------------------------------------------- redirected folders (USB sticks) */

/* caller holds driveLock and ctx->rdpdr is set */
static BOOL drive_announce_locked(spikeContext* ctx, spikeDrive* drive)
{
	const char* args[] = { drive->name, drive->path, drive->name };
	RDPDR_DEVICE* device = freerdp_device_new(RDPDR_DTYP_FILESYSTEM, ARRAYSIZE(args), args);
	if (!device)
		return FALSE;

	const UINT rc = ctx->rdpdr->RdpdrRegisterDevice(ctx->rdpdr, device, &drive->id);
	freerdp_device_free(device);

	if (rc != CHANNEL_RC_OK)
	{
		if (drive->failures++ == 0)
			PERF("drive '%s' (%s) not taken yet: 0x%08x, retrying", drive->name, drive->path, rc);
		return FALSE;
	}

	drive->announced = TRUE;
	PERF("drive '%s' (%s) announced as id %u after %u retries", drive->name, drive->path, drive->id,
	     drive->failures);
	return TRUE;
}

static void drives_flush_locked(spikeContext* ctx)
{
	if (!ctx->rdpdr)
		return;

	for (size_t i = 0; i < MAX_DRIVES; i++)
	{
		spikeDrive* drive = &ctx->drives[i];
		if (drive->used && !drive->announced)
			drive_announce_locked(ctx, drive);
	}
}

/* called from the session loop, roughly once a second */
static void drives_retry(spikeContext* ctx)
{
	pthread_mutex_lock(&ctx->driveLock);
	drives_flush_locked(ctx);
	pthread_mutex_unlock(&ctx->driveLock);
}

static BOOL drive_add(spikeContext* ctx, const char* name, const char* path)
{
	BOOL ok = FALSE;

	pthread_mutex_lock(&ctx->driveLock);

	spikeDrive* slot = NULL;
	for (size_t i = 0; i < MAX_DRIVES; i++)
	{
		spikeDrive* drive = &ctx->drives[i];
		if (drive->used && (strcmp(drive->path, path) == 0))
		{
			PERF("drive '%s' (%s) is already redirected", drive->name, path);
			goto out;
		}
		if (!drive->used && !slot)
			slot = drive;
	}

	if (!slot)
	{
		PERF("no free slot for drive '%s' (%s), %d already redirected", name, path, MAX_DRIVES);
		goto out;
	}

	memset(slot, 0, sizeof(*slot));
	strncpy(slot->name, name, sizeof(slot->name) - 1);
	strncpy(slot->path, path, sizeof(slot->path) - 1);
	slot->used = TRUE;
	ok = TRUE;

	if (ctx->rdpdr)
		ok = drive_announce_locked(ctx, slot);
	else
		PERF("drive '%s' (%s) queued, rdpdr channel is not up yet", slot->name, slot->path);

out:
	pthread_mutex_unlock(&ctx->driveLock);
	return ok;
}

static BOOL drive_remove(spikeContext* ctx, const char* path)
{
	BOOL ok = FALSE;

	pthread_mutex_lock(&ctx->driveLock);

	for (size_t i = 0; i < MAX_DRIVES; i++)
	{
		spikeDrive* drive = &ctx->drives[i];
		if (!drive->used || (strcmp(drive->path, path) != 0))
			continue;

		if (drive->announced && ctx->rdpdr)
		{
			const uint32_t ids[] = { drive->id };
			const UINT rc = ctx->rdpdr->RdpdrUnregisterDevice(ctx->rdpdr, 1, ids);
			PERF("drive '%s' (%s) withdrawn: 0x%08x", drive->name, drive->path, rc);
			ok = (rc == CHANNEL_RC_OK);
		}
		else
		{
			PERF("drive '%s' (%s) dropped before it was announced", drive->name, drive->path);
			ok = TRUE;
		}

		memset(drive, 0, sizeof(*drive));
		break;
	}

	pthread_mutex_unlock(&ctx->driveLock);
	return ok;
}

static void spike_on_channel_connected(void* context, const ChannelConnectedEventArgs* e)
{
	spikeContext* ctx = (spikeContext*)context;

	freerdp_client_OnChannelConnectedEventHandler(context, e);

	if (strcmp(e->name, RDPGFX_DVC_CHANNEL_NAME) == 0)
	{
		RdpgfxClientContext* gfx = (RdpgfxClientContext*)e->pInterface;
		if (gfx && gfx->SurfaceCommand && gfx->EndFrame)
		{
			ctx->gfx = gfx;
			ctx->origSurfaceCommand = gfx->SurfaceCommand;
			ctx->origEndFrame = gfx->EndFrame;
			gfx->SurfaceCommand = spike_gfx_surface_command;
			gfx->EndFrame = spike_gfx_end_frame;
			PERF("graphics pipeline (rdpgfx) channel connected");
		}
	}
	else if (strcmp(e->name, RDPDR_SVC_CHANNEL_NAME) == 0)
	{
		pthread_mutex_lock(&ctx->driveLock);
		ctx->rdpdr = (RdpdrClientContext*)e->pInterface;
		PERF("device redirection (rdpdr) channel connected");
		drives_flush_locked(ctx);
		pthread_mutex_unlock(&ctx->driveLock);
	}
}

static void spike_on_channel_disconnected(void* context, const ChannelDisconnectedEventArgs* e)
{
	spikeContext* ctx = (spikeContext*)context;

	if (strcmp(e->name, RDPDR_SVC_CHANNEL_NAME) == 0)
	{
		pthread_mutex_lock(&ctx->driveLock);
		ctx->rdpdr = NULL;
		for (size_t i = 0; i < MAX_DRIVES; i++)
			ctx->drives[i].announced = FALSE;
		pthread_mutex_unlock(&ctx->driveLock);
		PERF("device redirection (rdpdr) channel disconnected");
	}

	if ((strcmp(e->name, RDPGFX_DVC_CHANNEL_NAME) == 0) && ctx->gfx)
	{
		ctx->gfx->SurfaceCommand = ctx->origSurfaceCommand;
		ctx->gfx->EndFrame = ctx->origEndFrame;
		ctx->gfx = NULL;
	}

	freerdp_client_OnChannelDisconnectedEventHandler(context, e);
}

/* ------------------------------------------------------------------ pointer */

static void call_void(jmethodID method);

static BOOL spike_pointer_new(rdpContext* context, rdpPointer* pointer)
{
	spikePointer* ptr = (spikePointer*)pointer;

	ptr->size = 4ull * pointer->width * pointer->height;
	ptr->data = winpr_aligned_malloc(ptr->size, 16);
	if (!ptr->data)
		return FALSE;

	if (!freerdp_image_copy_from_pointer_data(
	        ptr->data, PIXEL_FORMAT_BGRA32, 0, 0, 0, pointer->width, pointer->height,
	        pointer->xorMaskData, pointer->lengthXorMask, pointer->andMaskData,
	        pointer->lengthAndMask, pointer->xorBpp, &context->gdi->palette))
	{
		winpr_aligned_free(ptr->data);
		ptr->data = NULL;
		return FALSE;
	}
	return TRUE;
}

static void spike_pointer_free(rdpContext* context, rdpPointer* pointer)
{
	WINPR_UNUSED(context);
	spikePointer* ptr = (spikePointer*)pointer;
	winpr_aligned_free(ptr->data);
	ptr->data = NULL;

	if (ptr->sent && gNativeClass && gOnPointerFree)
	{
		BOOL attached = FALSE;
		JNIEnv* env = attach(&attached);
		if (env)
		{
			(*env)->CallStaticVoidMethod(env, gNativeClass, gOnPointerFree,
			                             (jlong)(intptr_t)pointer);
			if ((*env)->ExceptionCheck(env))
				(*env)->ExceptionClear(env);
			detach(attached);
		}
	}
	ptr->sent = FALSE;
}

static BOOL spike_pointer_set(rdpContext* context, rdpPointer* pointer)
{
	spikeContext* ctx = (spikeContext*)context;
	spikePointer* ptr = (spikePointer*)pointer;
	if (!ptr->data)
		return TRUE;

	if (ctx->cursorNative)
	{
		const cursorChange change = { .setVisible = TRUE,
			                          .visible = TRUE,
			                          .shape = pointer,
			                          .pixels = ptr->data };
		cursor_update(ctx, &change);
		if (!ctx->cursorAnnounced)
		{
			/* from now on we draw the cursor: tell Java to hide the system pointer for good */
			ctx->cursorAnnounced = TRUE;
			call_void(gOnPointerHidden);
		}
		return TRUE;
	}

	if (!gNativeClass || !gOnPointerSet || !gOnPointerSelect)
		return TRUE;

	BOOL attached = FALSE;
	JNIEnv* env = attach(&attached);
	if (!env)
		return TRUE;

	const jlong id = (jlong)(intptr_t)pointer;
	jboolean known = JNI_FALSE;

	/* Re-creating the Android PointerIcon on every shape change makes the system arrow flash,
	 * so the pixels cross JNI only once per pointer and Java keeps the icon. */
	if (ptr->sent)
		known = (*env)->CallStaticBooleanMethod(env, gNativeClass, gOnPointerSelect, id);

	if (!known)
	{
		const jsize count = (jsize)(pointer->width * pointer->height);
		jintArray pixels = (*env)->NewIntArray(env, count);
		if (pixels)
		{
			(*env)->SetIntArrayRegion(env, pixels, 0, count, (const jint*)ptr->data);
			(*env)->CallStaticVoidMethod(env, gNativeClass, gOnPointerSet, id, pixels,
			                             (jint)pointer->width, (jint)pointer->height,
			                             (jint)pointer->xPos, (jint)pointer->yPos);
			(*env)->DeleteLocalRef(env, pixels);
			ptr->sent = TRUE;
		}
	}

	if ((*env)->ExceptionCheck(env))
		(*env)->ExceptionClear(env);
	detach(attached);
	return TRUE;
}

static void call_void(jmethodID method)
{
	if (!gNativeClass || !method)
		return;
	BOOL attached = FALSE;
	JNIEnv* env = attach(&attached);
	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, gNativeClass, method);
	if ((*env)->ExceptionCheck(env))
		(*env)->ExceptionClear(env);
	detach(attached);
}

static BOOL spike_pointer_set_null(rdpContext* context)
{
	spikeContext* ctx = (spikeContext*)context;
	if (ctx->cursorNative)
	{
		const cursorChange change = { .setVisible = TRUE, .visible = FALSE };
		cursor_update(ctx, &change);
		return TRUE;
	}
	call_void(gOnPointerHidden);
	return TRUE;
}

static BOOL spike_pointer_set_default(rdpContext* context)
{
	spikeContext* ctx = (spikeContext*)context;
	if (ctx->cursorNative)
	{
		/* no shape of our own for the "system default": keep showing the last one */
		const cursorChange change = { .setVisible = TRUE, .visible = TRUE };
		cursor_update(ctx, &change);
		return TRUE;
	}
	call_void(gOnPointerDefault);
	return TRUE;
}

static BOOL spike_pointer_set_position(rdpContext* context, UINT32 x, UINT32 y)
{
	WINPR_UNUSED(context);
	WINPR_UNUSED(x);
	WINPR_UNUSED(y);
	return TRUE;
}

static void register_pointer(rdpGraphics* graphics)
{
	rdpPointer pointer = { 0 };
	pointer.size = sizeof(spikePointer);
	pointer.New = spike_pointer_new;
	pointer.Free = spike_pointer_free;
	pointer.Set = spike_pointer_set;
	pointer.SetNull = spike_pointer_set_null;
	pointer.SetDefault = spike_pointer_set_default;
	pointer.SetPosition = spike_pointer_set_position;
	graphics_register_pointer(graphics, &pointer);
}

/* ------------------------------------------------------------------ connection life cycle */

static BOOL spike_pre_connect(freerdp* instance)
{
	rdpContext* context = instance->context;

	if (PubSub_SubscribeChannelConnected(context->pubSub, spike_on_channel_connected) < 0)
		return FALSE;
	if (PubSub_SubscribeChannelDisconnected(context->pubSub, spike_on_channel_disconnected) < 0)
		return FALSE;
	return TRUE;
}

static BOOL spike_post_connect(freerdp* instance)
{
	rdpContext* context = instance->context;
	spikeContext* ctx = (spikeContext*)context;
	rdpSettings* settings = context->settings;

	if (!gdi_init(instance, PIXEL_FORMAT_RGBX32))
		return FALSE;

	register_pointer(context->graphics);

	context->update->BeginPaint = spike_begin_paint;
	context->update->EndPaint = spike_end_paint;
	context->update->DesktopResize = spike_desktop_resize;

	pthread_mutex_lock(&ctx->windowLock);
	ctx->connected = TRUE;
	apply_window_geometry(ctx);
	pthread_mutex_unlock(&ctx->windowLock);

	const UINT32 w = freerdp_settings_get_uint32(settings, FreeRDP_DesktopWidth);
	const UINT32 h = freerdp_settings_get_uint32(settings, FreeRDP_DesktopHeight);
	PERF("connected: %ux%u, gfx=%d h264=%d avc444=%d", w, h,
	     freerdp_settings_get_bool(settings, FreeRDP_SupportGraphicsPipeline),
	     freerdp_settings_get_bool(settings, FreeRDP_GfxH264),
	     freerdp_settings_get_bool(settings, FreeRDP_GfxAVC444));

	if (gNativeClass && gOnConnected)
	{
		BOOL attached = FALSE;
		JNIEnv* env = attach(&attached);
		if (env)
		{
			(*env)->CallStaticVoidMethod(env, gNativeClass, gOnConnected, (jint)w, (jint)h);
			if ((*env)->ExceptionCheck(env))
				(*env)->ExceptionClear(env);
			detach(attached);
		}
	}
	return TRUE;
}

static void spike_post_disconnect(freerdp* instance)
{
	spikeContext* ctx = (spikeContext*)instance->context;

	pthread_mutex_lock(&ctx->windowLock);
	ctx->connected = FALSE;
	pthread_mutex_unlock(&ctx->windowLock);

	gdi_free(instance);
}

/*
 * Certificate verification.
 *
 * The experiment connected with "/cert:ignore" and FreeRDP rightly logged that this prevents MITM
 * attacks from being detected. A product cannot ship that. FreeRDP already implements trust on
 * first use - it keeps the accepted fingerprints in $HOME/.config/freerdp/known_hosts2, and HOME
 * is the app's private files directory - so all that is missing is asking the user. That is what
 * these two callbacks do: they block the FreeRDP thread while Java puts a dialog on the session
 * screen, and turn the answer into FreeRDP's return codes.
 *
 *   1 = trust it and remember the fingerprint     2 = only for this session     0 = refuse
 *
 * With no Java side reachable the answer is 0. Refusing is the only safe default here; a box that
 * silently accepts whatever answers on the network is exactly what we are getting rid of.
 */
static DWORD spike_ask_about_certificate(const char* host, UINT16 port, const char* common_name,
                                         const char* subject, const char* issuer,
                                         const char* fingerprint, const char* old_fingerprint,
                                         DWORD flags)
{
	if (!gNativeClass || !gOnVerifyCertificate)
	{
		LOGE("no Java side to ask about the certificate of %s, refusing", host ? host : "?");
		return 0;
	}

	BOOL attached = FALSE;
	JNIEnv* env = attach(&attached);
	if (!env)
	{
		LOGE("could not attach to the VM to ask about the certificate, refusing");
		return 0;
	}

	jstring jhost = (*env)->NewStringUTF(env, host ? host : "");
	jstring jcommon = (*env)->NewStringUTF(env, common_name ? common_name : "");
	jstring jsubject = (*env)->NewStringUTF(env, subject ? subject : "");
	jstring jissuer = (*env)->NewStringUTF(env, issuer ? issuer : "");
	jstring jprint = (*env)->NewStringUTF(env, fingerprint ? fingerprint : "");
	jstring jold = old_fingerprint ? (*env)->NewStringUTF(env, old_fingerprint) : NULL;

	jint answer = 0;
	if (jhost && jcommon && jsubject && jissuer && jprint)
	{
		answer = (*env)->CallStaticIntMethod(env, gNativeClass, gOnVerifyCertificate, jhost,
		                                     (jint)port, jcommon, jsubject, jissuer, jprint, jold,
		                                     (jint)flags);
		if ((*env)->ExceptionCheck(env))
		{
			(*env)->ExceptionDescribe(env);
			(*env)->ExceptionClear(env);
			answer = 0;
		}
	}

	if (jhost)
		(*env)->DeleteLocalRef(env, jhost);
	if (jcommon)
		(*env)->DeleteLocalRef(env, jcommon);
	if (jsubject)
		(*env)->DeleteLocalRef(env, jsubject);
	if (jissuer)
		(*env)->DeleteLocalRef(env, jissuer);
	if (jprint)
		(*env)->DeleteLocalRef(env, jprint);
	if (jold)
		(*env)->DeleteLocalRef(env, jold);
	detach(attached);

	LOGI("certificate of %s:%u (%s) -> %s", host ? host : "?", (unsigned)port,
	     fingerprint ? fingerprint : "?",
	     answer == 1 ? "trusted and remembered" : (answer == 2 ? "accepted once" : "refused"));
	return (DWORD)answer;
}

static DWORD spike_verify_certificate(freerdp* instance, const char* host, UINT16 port,
                                      const char* common_name, const char* subject,
                                      const char* issuer, const char* fingerprint, DWORD flags)
{
	WINPR_UNUSED(instance);
	return spike_ask_about_certificate(host, port, common_name, subject, issuer, fingerprint, NULL,
	                                   flags);
}

static DWORD spike_verify_changed_certificate(freerdp* instance, const char* host, UINT16 port,
                                              const char* common_name, const char* subject,
                                              const char* issuer, const char* new_fingerprint,
                                              const char* old_subject, const char* old_issuer,
                                              const char* old_fingerprint, DWORD flags)
{
	WINPR_UNUSED(instance);
	WINPR_UNUSED(old_subject);
	WINPR_UNUSED(old_issuer);
	/* A fingerprint that changed on a server we already know is the case worth shouting about:
	   either the server was rebuilt, or somebody is sitting in the middle. Java gets the old one
	   as well so it can say which of the two it looks like. */
	LOGI("the certificate of %s:%u changed", host ? host : "?", (unsigned)port);
	return spike_ask_about_certificate(host, port, common_name, subject, issuer, new_fingerprint,
	                                   old_fingerprint ? old_fingerprint : "", flags);
}

static DWORD WINAPI spike_thread(LPVOID param)
{
	freerdp* instance = (freerdp*)param;
	rdpContext* context = instance->context;
	UINT32 error = 0;
	/* The RDP-level reason the session ended (ERRINFO_*). Zero after a plain network drop; set
	   when Windows itself ended the session, e.g. the user logging off. Java tells the two apart
	   to decide whether to reconnect or to go quietly back to the connection screen. */
	UINT32 info = 0;
	const char* errorName = "";

	if (freerdp_client_start(context) != CHANNEL_RC_OK)
	{
		error = 1;
		errorName = "freerdp_client_start failed";
		goto out;
	}

	if (!freerdp_connect(instance))
	{
		error = freerdp_get_last_error(context);
		errorName = freerdp_get_last_error_string(error);
		LOGE("connect failed: 0x%08x %s", error, errorName);
	}
	else
	{
		while (!freerdp_shall_disconnect_context(context))
		{
			HANDLE handles[MAXIMUM_WAIT_OBJECTS] = { 0 };
			const DWORD count = freerdp_get_event_handles(context, handles, ARRAYSIZE(handles));
			if (count == 0)
			{
				LOGE("freerdp_get_event_handles failed");
				break;
			}

			if (WaitForMultipleObjects(count, handles, FALSE, 1000) == WAIT_FAILED)
			{
				LOGE("WaitForMultipleObjects failed");
				break;
			}

			drives_retry((spikeContext*)context);

			if (!freerdp_check_event_handles(context))
			{
				if (freerdp_get_last_error(context) == FREERDP_ERROR_SUCCESS)
					LOGI("session ended by the server");
				break;
			}
		}

		error = freerdp_get_last_error(context);
		info = freerdp_error_info(instance);
		if (error == FREERDP_ERROR_SUCCESS)
			/* a normal logoff / disconnect is not an error */
			LOGI("disconnected, error info 0x%08x", info);
		else
			errorName = freerdp_get_last_error_string(error);

		freerdp_disconnect(instance);
	}

	freerdp_client_stop(context);

out:
	PERF("session finished: 0x%08x %s (error info 0x%08x)", error, errorName, info);

	if (gNativeClass && gOnDisconnected)
	{
		BOOL attached = FALSE;
		JNIEnv* env = attach(&attached);
		if (env)
		{
			jstring msg = (*env)->NewStringUTF(env, errorName ? errorName : "");
			(*env)->CallStaticVoidMethod(env, gNativeClass, gOnDisconnected, (jint)error,
			                             (jint)info, msg);
			if ((*env)->ExceptionCheck(env))
				(*env)->ExceptionClear(env);
			if (msg)
				(*env)->DeleteLocalRef(env, msg);
			detach(attached);
		}
	}
	return 0;
}

static BOOL spike_client_new(freerdp* instance, rdpContext* context)
{
	spikeContext* ctx = (spikeContext*)context;

	pthread_mutex_init(&ctx->windowLock, NULL);
	pthread_mutex_init(&ctx->stateLock, NULL);
	pthread_mutex_init(&ctx->driveLock, NULL);
	pthread_cond_init(&ctx->renderCond, NULL);
	ctx->renderRun = TRUE;
	ctx->renderStarted = (pthread_create(&ctx->renderThread, NULL, render_thread, ctx) == 0);
	if (!ctx->renderStarted)
		return FALSE;

	instance->PreConnect = spike_pre_connect;
	instance->PostConnect = spike_post_connect;
	instance->PostDisconnect = spike_post_disconnect;
	instance->VerifyCertificateEx = spike_verify_certificate;
	instance->VerifyChangedCertificateEx = spike_verify_changed_certificate;
	return TRUE;
}

static void spike_client_free(freerdp* instance, rdpContext* context)
{
	WINPR_UNUSED(instance);
	spikeContext* ctx = (spikeContext*)context;
	if (!ctx)
		return;

	if (ctx->renderStarted)
	{
		pthread_mutex_lock(&ctx->stateLock);
		ctx->renderRun = FALSE;
		pthread_cond_signal(&ctx->renderCond);
		pthread_mutex_unlock(&ctx->stateLock);
		pthread_join(ctx->renderThread, NULL);
		ctx->renderStarted = FALSE;
	}

	pthread_mutex_lock(&ctx->windowLock);
	if (ctx->window)
	{
		ANativeWindow_release(ctx->window);
		ctx->window = NULL;
	}
	free(ctx->cursorPixels);
	ctx->cursorPixels = NULL;
	ctx->cursorCapacity = 0;
	pthread_mutex_unlock(&ctx->windowLock);
	pthread_mutex_destroy(&ctx->windowLock);
	pthread_mutex_destroy(&ctx->stateLock);
	pthread_mutex_destroy(&ctx->driveLock);
	pthread_cond_destroy(&ctx->renderCond);
}

static int client_entry(RDP_CLIENT_ENTRY_POINTS* ep)
{
	ZeroMemory(ep, sizeof(RDP_CLIENT_ENTRY_POINTS));
	ep->Version = RDP_CLIENT_INTERFACE_VERSION;
	ep->Size = sizeof(RDP_CLIENT_ENTRY_POINTS_V1);
	ep->ContextSize = sizeof(spikeContext);
	ep->ClientNew = spike_client_new;
	ep->ClientFree = spike_client_free;
	return 0;
}

/* ------------------------------------------------------------------ JNI */

JNIEXPORT jlong JNICALL Java_tr_inversa_boxtordp_Native_nativeStart(JNIEnv* env, jclass cls,
                                                                     jstring filesDir,
                                                                     jobjectArray arguments,
                                                                     jboolean menuAnims,
                                                                     jboolean windowDrag,
                                                                     jboolean nativeCursor,
                                                                     jboolean drives)
{
	WINPR_UNUSED(cls);

	const char* home = (*env)->GetStringUTFChars(env, filesDir, NULL);
	if (home)
	{
		setenv("HOME", home, 1);
		spike_log_open(home);
		(*env)->ReleaseStringUTFChars(env, filesDir, home);
	}

	spikeContext* ctx = NULL;
	RDP_CLIENT_ENTRY_POINTS ep;
	client_entry(&ep);
	rdpContext* context = freerdp_client_context_new(&ep);
	if (!context)
	{
		LOGE("freerdp_client_context_new failed");
		return 0;
	}

	const jsize count = (*env)->GetArrayLength(env, arguments);
	char** argv = calloc((size_t)count + 1, sizeof(char*));
	if (!argv)
		goto fail;

	for (jsize i = 0; i < count; i++)
	{
		jstring str = (jstring)(*env)->GetObjectArrayElement(env, arguments, i);
		const char* raw = (*env)->GetStringUTFChars(env, str, NULL);
		argv[i] = _strdup(raw ? raw : "");
		if (raw)
			(*env)->ReleaseStringUTFChars(env, str, raw);
		(*env)->DeleteLocalRef(env, str);
	}

	const int status =
	    freerdp_client_settings_parse_command_line(context->settings, (int)count, argv, FALSE);

	for (jsize i = 0; i < count; i++)
		free(argv[i]);
	free(argv);

	if (status != 0)
	{
		LOGE("command line parsing failed: %d", status);
		goto fail;
	}

	/* "/network:" is evaluated after "menu-anims" by the parser and would override it */
	if (!freerdp_settings_set_bool(context->settings, FreeRDP_DisableMenuAnims, !menuAnims) ||
	    !freerdp_settings_set_bool(context->settings, FreeRDP_DisableFullWindowDrag, !windowDrag))
		goto fail;
	LOGI("experience: menu animations %s, full window drag %s", menuAnims ? "on" : "off",
	     windowDrag ? "on" : "off");

	if (drives && !freerdp_settings_set_bool(context->settings, FreeRDP_DeviceRedirection, TRUE))
		goto fail;
	LOGI("folder redirection: %s", drives ? "on (rdpdr loaded without any device yet)" : "off");

	ctx = (spikeContext*)context;
	ctx->cursorNative = nativeCursor ? TRUE : FALSE;
	LOGI("cursor: %s", ctx->cursorNative ? "drawn by the client" : "Android PointerIcon");
	ctx->thread = CreateThread(NULL, 0, spike_thread, context->instance, 0, NULL);
	if (!ctx->thread)
		goto fail;

	return (jlong)(intptr_t)context;

fail:
	freerdp_client_context_free(context);
	return 0;
}

JNIEXPORT jboolean JNICALL Java_tr_inversa_boxtordp_Native_nativeAddDrive(JNIEnv* env, jclass cls,
                                                                          jlong handle,
                                                                          jstring jname,
                                                                          jstring jpath)
{
	WINPR_UNUSED(cls);

	spikeContext* ctx = (spikeContext*)(intptr_t)handle;
	if (!ctx || !jname || !jpath)
		return JNI_FALSE;

	jboolean ok = JNI_FALSE;
	const char* name = (*env)->GetStringUTFChars(env, jname, NULL);
	const char* path = (*env)->GetStringUTFChars(env, jpath, NULL);
	if (name && path)
		ok = drive_add(ctx, name, path) ? JNI_TRUE : JNI_FALSE;

	if (name)
		(*env)->ReleaseStringUTFChars(env, jname, name);
	if (path)
		(*env)->ReleaseStringUTFChars(env, jpath, path);
	return ok;
}

JNIEXPORT jboolean JNICALL Java_tr_inversa_boxtordp_Native_nativeRemoveDrive(JNIEnv* env,
                                                                             jclass cls,
                                                                             jlong handle,
                                                                             jstring jpath)
{
	WINPR_UNUSED(cls);

	spikeContext* ctx = (spikeContext*)(intptr_t)handle;
	if (!ctx || !jpath)
		return JNI_FALSE;

	jboolean ok = JNI_FALSE;
	const char* path = (*env)->GetStringUTFChars(env, jpath, NULL);
	if (path)
	{
		ok = drive_remove(ctx, path) ? JNI_TRUE : JNI_FALSE;
		(*env)->ReleaseStringUTFChars(env, jpath, path);
	}
	return ok;
}

JNIEXPORT void JNICALL Java_tr_inversa_boxtordp_Native_nativeStop(JNIEnv* env, jclass cls,
                                                                   jlong handle)
{
	WINPR_UNUSED(env);
	WINPR_UNUSED(cls);
	rdpContext* context = (rdpContext*)(intptr_t)handle;
	if (!context)
		return;

	spikeContext* ctx = (spikeContext*)context;
	freerdp_abort_connect_context(context);
	if (ctx->thread)
	{
		(void)WaitForSingleObject(ctx->thread, 10000);
		(void)CloseHandle(ctx->thread);
		ctx->thread = NULL;
	}
	freerdp_client_context_free(context);
}

JNIEXPORT void JNICALL Java_tr_inversa_boxtordp_Native_nativeSetSurface(JNIEnv* env, jclass cls,
                                                                         jlong handle,
                                                                         jobject surface)
{
	WINPR_UNUSED(cls);
	spikeContext* ctx = (spikeContext*)(intptr_t)handle;
	if (!ctx)
		return;

	ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
	BOOL redraw = FALSE;

	pthread_mutex_lock(&ctx->windowLock);
	if (ctx->window)
		ANativeWindow_release(ctx->window);
	ctx->window = window;
	if (window && ctx->connected)
	{
		apply_window_geometry(ctx);
		redraw = TRUE;
	}
	pthread_mutex_unlock(&ctx->windowLock);

	if (redraw)
		add_dirty(ctx, 0, 0, INT_MAX / 2, INT_MAX / 2); /* clamped to the desktop size */
}

JNIEXPORT void JNICALL Java_tr_inversa_boxtordp_Native_nativeMouse(JNIEnv* env, jclass cls,
                                                                    jlong handle, jint flags,
                                                                    jint x, jint y)
{
	WINPR_UNUSED(env);
	WINPR_UNUSED(cls);
	spikeContext* ctx = (spikeContext*)(intptr_t)handle;
	if (!ctx || !ctx->connected)
		return;

	if (x < 0)
		x = 0;
	if (y < 0)
		y = 0;
	freerdp_input_send_mouse_event(ctx->common.context.input, (UINT16)flags, (UINT16)x,
	                               (UINT16)y);

	if (ctx->cursorNative && ((ctx->cursorX != x) || (ctx->cursorY != y)))
	{
		const cursorChange change = { .setPosition = TRUE, .x = x, .y = y };
		cursor_update(ctx, &change);
	}
}

/* evdevCode: Linux input event code as reported by KeyEvent.getScanCode() */
JNIEXPORT jboolean JNICALL Java_tr_inversa_boxtordp_Native_nativeKey(JNIEnv* env, jclass cls,
                                                                      jlong handle,
                                                                      jboolean down,
                                                                      jboolean repeat,
                                                                      jint evdevCode)
{
	WINPR_UNUSED(env);
	WINPR_UNUSED(cls);
	spikeContext* ctx = (spikeContext*)(intptr_t)handle;
	if (!ctx || !ctx->connected || (evdevCode <= 0) || (evdevCode >= 0xFF))
		return JNI_FALSE;

	const DWORD vk = GetVirtualKeyCodeFromKeycode((DWORD)evdevCode, WINPR_KEYCODE_TYPE_EVDEV);
	if ((vk == VK_NONE) || (vk == 0))
		return JNI_FALSE;

	const DWORD scancode = GetVirtualScanCodeFromVirtualKeyCode(vk, WINPR_KBD_TYPE_IBM_ENHANCED);
	if (scancode == 0)
		return JNI_FALSE;

	freerdp_input_send_keyboard_event_ex(ctx->common.context.input, down ? TRUE : FALSE,
	                                     repeat ? TRUE : FALSE, scancode);
	return JNI_TRUE;
}

/* Java side logging into the same file (logcat is filtered on some firmwares) */
JNIEXPORT void JNICALL Java_tr_inversa_boxtordp_Native_nativeLog(JNIEnv* env, jclass cls,
                                                                  jstring tag, jstring message)
{
	WINPR_UNUSED(cls);
	const char* t = (*env)->GetStringUTFChars(env, tag, NULL);
	const char* m = (*env)->GetStringUTFChars(env, message, NULL);
	if (t && m)
		spike_log(ANDROID_LOG_INFO, t, "%s", m);
	if (t)
		(*env)->ReleaseStringUTFChars(env, tag, t);
	if (m)
		(*env)->ReleaseStringUTFChars(env, message, m);
}

JNIEXPORT jstring JNICALL Java_tr_inversa_boxtordp_Native_nativeVersion(JNIEnv* env, jclass cls)
{
	WINPR_UNUSED(cls);
	return (*env)->NewStringUTF(env, freerdp_get_build_config());
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved)
{
	WINPR_UNUSED(reserved);
	JNIEnv* env = NULL;

	gVm = vm;
	if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK)
		return JNI_ERR;

	jclass cls = (*env)->FindClass(env, JAVA_CLASS);
	if (!cls)
		return JNI_ERR;

	gNativeClass = (jclass)(*env)->NewGlobalRef(env, cls);
	gOnConnected = (*env)->GetStaticMethodID(env, cls, "onConnected", "(II)V");
	gOnDisconnected =
	    (*env)->GetStaticMethodID(env, cls, "onDisconnected", "(IILjava/lang/String;)V");
	gOnPointerSet = (*env)->GetStaticMethodID(env, cls, "onPointerSet", "(J[IIIII)V");
	gOnPointerSelect = (*env)->GetStaticMethodID(env, cls, "onPointerSelect", "(J)Z");
	gOnPointerFree = (*env)->GetStaticMethodID(env, cls, "onPointerFree", "(J)V");
	gOnPointerHidden = (*env)->GetStaticMethodID(env, cls, "onPointerHidden", "()V");
	gOnPointerDefault = (*env)->GetStaticMethodID(env, cls, "onPointerDefault", "()V");
	gOnVerifyCertificate = (*env)->GetStaticMethodID(
	    env, cls, "onVerifyCertificate",
	    "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/"
	    "String;Ljava/lang/String;I)I");
	if ((*env)->ExceptionCheck(env))
	{
		(*env)->ExceptionDescribe(env);
		(*env)->ExceptionClear(env);
		return JNI_ERR;
	}
	return JNI_VERSION_1_6;
}
